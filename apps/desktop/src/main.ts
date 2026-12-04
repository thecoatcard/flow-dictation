import {
  app,
  BrowserWindow,
  clipboard,
  dialog,
  ipcMain,
  Menu,
  nativeTheme,
  powerMonitor,
  screen,
  shell,
  Tray,
} from 'electron';
import { randomUUID } from 'node:crypto';
import { readFile, stat, writeFile } from 'node:fs/promises';
import * as path from 'node:path';
import { uIOhook, UiohookKey } from 'uiohook-napi';
import {
  classifyError,
  exportPersonalization,
  friendlyMessage,
  cleanLanguage,
  importPersonalization,
  estimateCost,
  summarizeStyle,
  editSelection,
  applyAskResult,
  askFlow,
  checkGatewayStatus,
  clearReminder,
  createBackendWarmer,
  createGatewayCleanupClient,
  createGatewaySpeaker,
  createGatewayLiveConnect,
  fetchGatewayUsage,
  fetchGatewayUsageEvents,
  formatWhen,
  GatewayError,
  removeNote,
  removeReminder,
  requestGatewayOtp,
  snoozeReminder,
  learnTerms,
  processTranscript,
  cleanupSystemFor,
  rememberApp,
  SttSession,
  type AppSettings,
  type CleanupClient,
  type GatewayOperation,
  type GatewayPlatform,
  type LiveConnect,
} from '@flow/core';
import { activeAppId, activeWindowTitle } from './active-window';
import { MicCapture } from './capture';
import { ConfigStore } from './config-store';
import { debugLog } from './debug-log';
import { Dictation } from './dictation';
import { createHotkeyHandler, parseCombo, type Chord } from './hotkey';
import { Inserter } from './inserter';
import { AnswerWindow } from './answer-window';
import { Overlay } from './overlay-window';
import { setSynthesizer, speak, stopSpeaking } from './speech';
import { checkPermissions, openPermissionSettings } from './permissions';
import { GatewayVault } from './secret';
import { GatewaySessionManager } from './gateway-session';
import { friendlyAuthError } from './auth-errors';
import { aiAllowed, resolveStartup, SIGN_IN_PROMPT } from './startup';
import {
  checkForUpdatesNow,
  getUpdateStatus,
  installUpdateNow,
  onUpdateStatus,
  startAutoUpdate,
} from './updater';
import { HistoryStore } from './history-store';
import { MemoryStore } from './memory-store';
import { ReminderWatcher } from './reminder-watcher';
import { UsageStore } from './usage-store';
import { isOutputMuted, setOutputMuted } from './win-audio';

const APP_NAME = 'Flow';
const HOTKEYS = [
  { id: 'CtrlRight', label: 'Right Ctrl' },
  { id: 'AltRight', label: 'Right Alt / Option' },
  { id: 'ShiftRight', label: 'Right Shift' },
  // The Copilot key sends Win+Shift+F23; F23 is the last key of that chord.
  { id: 'F23', label: 'Copilot key (F23)' },
  { id: 'F8', label: 'F8' },
  { id: 'F9', label: 'F9' },
  { id: 'F10', label: 'F10' },
  { id: 'F11', label: 'F11' },
  { id: 'F12', label: 'F12' },
];
const DEFAULT_HOTKEY = process.platform === 'darwin' ? 'AltRight' : 'CtrlRight';
const KEY_CODES = UiohookKey as Record<string, number>;
const isPreset = (id: string) => HOTKEYS.some((h) => h.id === id);
/** The Command Mode combination, or a key code that never occurs when it is turned off. */
const commandChordFor = (label: string): Chord =>
  parseCombo(label, KEY_CODES)?.chord ?? { key: -1 };
/** A preset key, or a saved combination like "Ctrl+Alt+D"; anything else falls back to the default. */
const chordFor = (id: string): Chord =>
  isPreset(id)
    ? { key: KEY_CODES[id]!, ...(id === 'F23' ? { tapOnly: true } : {}) } // the Copilot key cannot be held
    : (parseCombo(id, KEY_CODES)?.chord ?? { key: KEY_CODES[DEFAULT_HOTKEY]! });

/** Icons live in apps/desktop/assets, next to dist/ in dev and inside app.asar when packaged. */
const asset = (file: string) => path.join(__dirname, '..', 'assets', file);

let tray: Tray | null = null;
let settings: BrowserWindow | null = null;
let login: BrowserWindow | null = null;
/** Set at startup: shows the sign-in window. */
let signedInNow: () => boolean = () => false;

interface Services {
  store: ConfigStore;
  gateway: GatewayVault;
  auth: GatewaySessionManager;
  mic: MicCapture;
  usage: UsageStore;
  history: HistoryStore;
  memory: MemoryStore;
}

const PROD_GATEWAY_URL = 'https://aimagicbackend.onrender.com';
// The env override is for development only; a packaged app always talks to the real backend.
const DEFAULT_GATEWAY_URL =
  (!app.isPackaged && process.env.AIMAGIC_API_URL?.trim()) || PROD_GATEWAY_URL;

/** Gate for the hotkeys: when signed out, say so on the pill and bring the sign-in window forward. */
function requireSignIn(svc: Pick<Services, 'auth'>, overlay: Overlay): boolean {
  return aiAllowed(svc.auth, () => {
    overlay.show({ state: 'error', message: SIGN_IN_PROMPT });
    openLogin();
  });
}

const hasAiAuth = (svc: Pick<Services, 'auth'>): boolean => svc.auth.isSignedIn();

function makeLiveConnect(svc: Pick<Services, 'auth'>): LiveConnect {
  return createGatewayLiveConnect(svc.auth.clientConfig());
}

const warmer = createBackendWarmer(DEFAULT_GATEWAY_URL);

function makeCleanupClient(
  svc: Pick<Services, 'auth'>,
  operation: GatewayOperation,
  onUsage?: (u: { inputTokens: number; outputTokens: number }) => void,
): CleanupClient {
  return createGatewayCleanupClient(svc.auth.clientConfig(), { operation, onUsage });
}

function currentGatewayPlatform(): GatewayPlatform {
  if (process.platform === 'win32') return 'windows';
  if (process.platform === 'darwin') return 'macos';
  return 'linux';
}

function authStatusView(svc: Pick<Services, 'auth' | 'gateway'>): AuthStatusDto {
  const gw = svc.gateway.get();
  return {
    signedIn: gw !== null,
    email: gw?.email ?? '',
    baseUrl: gw?.baseUrl ?? '',
    installationId: gw?.installationId ?? '',
    secureStorage: svc.gateway.available,
  };
}

function openSettings(): void {
  if (settings && !settings.isDestroyed()) {
    settings.show();
    settings.focus();
    return;
  }
  const win = new BrowserWindow({
    width: 940,
    height: 700,
    minWidth: 780,
    minHeight: 560,
    show: false, // shown once painted, so there is no white flash before the dark theme applies
    title: `${APP_NAME} Settings`,
    icon: asset('icon.png'),
    backgroundColor: nativeTheme.shouldUseDarkColors ? '#05080f' : '#fcfcfd',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      sandbox: true,
    },
  });
  settings = win;
  win.setMenuBarVisibility(false);
  win.once('ready-to-show', () => win.show());
  void win.loadFile(path.join(__dirname, 'settings.html'));
}

/** The dedicated sign-in window. One at a time; asking again just brings it to the front. */
function openLogin(): void {
  if (login && !login.isDestroyed()) {
    if (login.isMinimized()) login.restore();
    login.show();
    login.focus();
    return;
  }
  const win = new BrowserWindow({
    width: 480,
    height: 680,
    resizable: false,
    maximizable: false,
    fullscreenable: false,
    show: false,
    center: true,
    title: `Sign in to ${APP_NAME}`,
    icon: asset('icon.png'),
    backgroundColor: nativeTheme.shouldUseDarkColors ? '#05080f' : '#fcfcfd',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      sandbox: true,
    },
  });
  login = win;
  win.setMenuBarVisibility(false);
  win.once('ready-to-show', () => {
    win.show();
    win.focus();
  });
  win.on('closed', () => {
    if (login === win) login = null;
  });
  void win.loadFile(path.join(__dirname, 'login.html'));
}

/** Tray click, second launch, floating icon: settings when signed in, the sign-in window when not. */
function openApp(): void {
  if (signedInNow()) openSettings();
  else openLogin();
}

function createTray(dictation: Dictation): void {
  tray = new Tray(asset(process.platform === 'win32' ? 'tray.ico' : 'tray.png'));
  tray.setToolTip(APP_NAME);
  tray.setContextMenu(
    Menu.buildFromTemplate([
      {
        label: 'Copy last dictation',
        click: () => dictation.lastText && clipboard.writeText(dictation.lastText),
      },
      { label: 'Settings…', click: openApp },
      {
        label: 'Check for updates',
        click: () => {
          openApp();
          settings?.webContents.send('settings:page', 'updates');
          void checkForUpdatesNow();
        },
      },
      { type: 'separator' },
      { label: 'Quit', click: () => app.quit() },
    ]),
  );
  tray.on('click', openApp);
}

/** Safe text for a gateway failure. Never includes tokens. */
function gatewayErrText(e: unknown): string {
  if (e instanceof GatewayError) return e.message || `Request failed (${e.status ?? 'unknown'}).`;
  return classifyError(e) === 'other' ? errText(e) : friendlyMessage(e);
}

const errText = (e: unknown) => (e instanceof Error ? e.message : 'Something went wrong.');

/** Mutes the PC's output while recording and restores it, only if this app did the muting. */
function ducking(enabled: () => boolean): { begin(): void; end(): void } {
  let timer: NodeJS.Timeout | undefined;
  let weMuted = false;
  return {
    begin() {
      if (!enabled() || timer || weMuted) return;
      // A moment later, so the start chime is heard before the sound goes quiet.
      timer = setTimeout(() => {
        timer = undefined;
        if (isOutputMuted() === false && setOutputMuted(true)) weMuted = true;
      }, 320);
    },
    end() {
      if (timer) clearTimeout(timer);
      timer = undefined;
      if (weMuted) {
        setOutputMuted(false);
        weMuted = false;
      }
    },
  };
}

let keyTestUntil = 0;
let endMedia: (() => void) | null = null;
/** Remembers how to end the muting, so quitting Flow mid-dictation never leaves the PC silent. */
function restoreOnQuit(media: { begin(): void; end(): void }): { begin(): void; end(): void } {
  endMedia = () => media.end();
  return media;
}

function createDictation(
  svc: Services,
  overlay: Overlay,
  answers: AnswerWindow,
): Dictation {
  const { store, mic, usage, history, memory } = svc;
  const inserter = new Inserter();
  // Natural read-aloud voice. Signed out or any failure falls back to the system voice.
  setSynthesizer((text, signal) =>
    createGatewaySpeaker(svc.auth.clientConfig(), { operation: 'dictation_speak' }).synthesize(text, signal),
  );
  return new Dictation({
    mic: {
      start: (onChunk) => mic.start(onChunk, store.get().app.micDeviceId || undefined),
      stop: () => mic.stop(),
    },
    newStt: () => new SttSession(makeLiveConnect(svc)),
    activeApp: async () => {
      const id = await activeAppId();
      if (id && store.get().app.recentApps[0] !== id)
        store.update((c) => (c.app.recentApps = rememberApp(c.app.recentApps, id)));
      return id;
    },
    command: (selection, instruction) =>
      editSelection(selection, instruction, {
        config: store.get(),
        client: makeCleanupClient(svc, 'dictation_command', (u) => usage.add(u)),
        onError: (e) => debugLog('command-error', { kind: classifyError(e) }),
        onReject: (reason) => debugLog('command-reject', { reason }),
      }),
    // Ask answers a question, or saves a note, sets or cancels a reminder; what it did is shown in the card.
    ask: async (question) => {
      const now = new Date();
      const m = memory.get();
      const result = await askFlow(
        question,
        { now, notes: m.notes, reminders: m.reminders, useNotes: store.get().app.askUsesNotes },
        {
          config: store.get(),
          client: makeCleanupClient(svc, 'dictation_ask', (u) => usage.add(u)),
          onError: (e) => debugLog('ask-error', { kind: classifyError(e) }),
        },
      );
      if (!result) return null;
      const done = applyAskResult(m, result, now, randomUUID);
      memory.set(done.memory);
      debugLog('ask-action', { action: result.kind });
      return done.message;
    },
    showAnswer: (question, answer) => answers.show(question, answer),
    speak: (text) => speak(text),
    lastSaved: () => history.list()[0]?.text,
    activeTitle: async () => (store.get().app.useWindowContext ? activeWindowTitle() : undefined),
    cleanupSystem: (appId, title) => cleanupSystemFor(store.get(), appId, { app: appId, title }),
    process: (transcript, appId, title, serverCleaned) =>
      processTranscript(transcript, {
        config: store.get(),
        appId,
        context: { app: appId, title },
        serverCleaned,
        onGatewayUsage: (u) => usage.add(u),
        client: makeCleanupClient(svc, 'dictation_cleanup', (u) => usage.add(u)),
        isWarming: warmer.isWarming,
        onError: (e) => debugLog('cleanup-error', { kind: classifyError(e) }),
      }),
    inserter,
    overlay: (s) => {
      if (s.state === 'listening') warmer.ping(); // wake a sleeping backend while the user speaks
      overlay.show(s);
    },
    log: debugLog,
    now: Date.now,
    recordUsage: (u) => usage.add(u),
    cue: (kind) => {
      if (store.get().app.soundCues) mic.cue(kind);
    },
    media: restoreOnQuit(ducking(() => store.get().app.muteWhileDictating)),
    recordHistory: (e) => {
      if (store.get().app.keepHistory) history.add(e.text, e.app);
    },
    describeError: friendlyMessage,
  });
}

/** Settings "debug record" button: record N seconds, show the final transcript. */
function registerDebugRecord(svc: Services, dictation: Dictation): void {
  const { store, mic } = svc;
  ipcMain.handle('debug:record', async (_e, seconds: number): Promise<DebugRecordResult> => {
    if (dictation.state !== 'idle') return { ok: false, error: 'Busy' };
    if (!hasAiAuth(svc)) return { ok: false, error: 'Sign in to AiMagic first.' };
    const stt = new SttSession(makeLiveConnect(svc));
    try {
      await mic.start((chunk) => stt.pushAudio(chunk), store.get().app.micDeviceId || undefined);
      await new Promise((r) => setTimeout(r, Math.min(Math.max(seconds, 1), 30) * 1000));
      await mic.stop();
      const r = await stt.finish();
      return { ok: true, text: r.text, finalizeMs: r.finalizeMs, timedOut: r.timedOut };
    } catch (err) {
      await mic.stop();
      void stt.finish().catch(() => undefined); // closes the socket opened for this attempt
      return { ok: false, error: friendlyMessage(err) };
    }
  });
}

function applyAutostart(enabled: boolean): void {
  // An unpackaged dev build would register bare electron.exe, which is wrong.
  if (app.isPackaged) app.setLoginItemSettings({ openAtLogin: enabled, path: process.execPath });
}

function registerSettings(svc: Services, overlay: Overlay): void {
  const { store, gateway, auth, mic, usage, history, memory } = svc;
  ipcMain.handle('memory:get', () => memory.get());
  ipcMain.handle('memory:remove-note', (_e, id: unknown) => {
    if (typeof id === 'string') memory.set(removeNote(memory.get(), id));
    return memory.get();
  });
  ipcMain.handle('memory:remove-reminder', (_e, id: unknown) => {
    if (typeof id === 'string') memory.set(removeReminder(memory.get(), id));
    return memory.get();
  });
  ipcMain.handle('history:list', (_e, query: unknown) =>
    history.list(typeof query === 'string' ? query : ''),
  );
  ipcMain.handle('history:copy', (_e, id: unknown) => {
    const e = typeof id === 'string' ? history.get(id) : undefined;
    if (e) clipboard.writeText(e.text);
    return !!e;
  });
  ipcMain.handle('history:remove', (_e, id: unknown) => {
    if (typeof id === 'string') history.remove(id);
  });
  ipcMain.handle('history:clear', () => history.clear());
  // The user fixed a dictation; the new names and technical terms in the fix are offered for the dictionary.
  ipcMain.handle('history:correct', (_e, id: unknown, text: unknown) => {
    const entry = typeof id === 'string' ? history.get(id) : undefined;
    if (!entry || typeof text !== 'string' || !text.trim()) return [];
    const before = entry.text;
    history.update(entry.id, text);
    return learnTerms(
      before,
      text,
      store.get().dictionary.map((d) => d.term),
    );
  });
  ipcMain.handle('cue:test', () => {
    mic.cue('start');
    setTimeout(() => mic.cue('stop'), 700);
  });
  ipcMain.handle('usage:get', () => {
    const { month, totals } = usage.current();
    return { month, totals, cost: estimateCost(totals, store.get().app.sttUsdPerHour) };
  });
  const view = (): SettingsDto => {
    const gw = gateway.get();
    return {
      app: { ...store.get().app, hotkey: store.get().app.hotkey || DEFAULT_HOTKEY },
      hotkeys: HOTKEYS,
      signedIn: gw !== null,
      email: gw?.email ?? '',
      secureStorage: gateway.available,
      packaged: app.isPackaged,
    };
  };
  ipcMain.handle('settings:get', view);
  ipcMain.handle('settings:set', (_e, patch: Partial<AppSettings>) => {
    store.update((c) => {
      Object.assign(c.app, patch); // migrateConfig drops invalid values
      if (!isPreset(c.app.hotkey)) c.app.hotkey = parseCombo(c.app.hotkey, KEY_CODES)?.label ?? '';
      const cmd = parseCombo(c.app.commandHotkey, KEY_CODES);
      c.app.commandHotkey = cmd && cmd.label !== c.app.hotkey ? cmd.label : '';
      const ask = parseCombo(c.app.askHotkey, KEY_CODES);
      c.app.askHotkey =
        ask && ask.label !== c.app.hotkey && ask.label !== c.app.commandHotkey ? ask.label : '';
    });
    if (typeof patch.autostart === 'boolean') applyAutostart(store.get().app.autostart);
    if ('overlay' in patch || 'overlayPos' in patch) overlay.refresh();
    return view();
  });
  ipcMain.handle('auth:status', () => authStatusView(svc));
  ipcMain.handle('auth:request-otp', async (_e, raw: unknown) => {
    const email = typeof raw === 'object' && raw !== null ? (raw as { email?: unknown }).email : '';
    if (typeof email !== 'string' || !/^\S+@\S+\.\S+$/.test(email.trim()))
      return { ok: false, error: 'Enter a valid email address.' };
    try {
      await requestGatewayOtp(DEFAULT_GATEWAY_URL, email);
      return { ok: true, message: 'Code sent. Check your email.' };
    } catch (e) {
      return { ok: false, error: friendlyAuthError(e) };
    }
  });
  ipcMain.handle('auth:verify-otp', async (_e, raw: unknown) => {
    const r = (typeof raw === 'object' && raw !== null ? raw : {}) as {
      email?: unknown;
      otp?: unknown;
      referralCode?: unknown;
    };
    if (typeof r.email !== 'string' || typeof r.otp !== 'string')
      return { ok: false, error: 'Enter your email and the code.' };
    if (!gateway.available)
      return { ok: false, error: 'Secure storage is not available on this PC, so you cannot sign in.' };
    try {
      await auth.signIn(DEFAULT_GATEWAY_URL, {
        email: r.email,
        otp: r.otp,
        platform: currentGatewayPlatform(),
        version: app.getVersion(),
        referralCode: typeof r.referralCode === 'string' ? r.referralCode : undefined,
      });
      if (login && !login.isDestroyed()) login.close();
      // First run: carry on into setup.
      if (!store.get().app.guideDismissed) openSettings();
      return { ok: true, status: authStatusView(svc) };
    } catch (e) {
      return { ok: false, error: friendlyAuthError(e) };
    }
  });
  ipcMain.handle('auth:logout', async () => {
    await auth.logout();
    // Signed out: the sign-in window comes back, and the settings window gets out of the way.
    if (settings && !settings.isDestroyed()) settings.close();
    openLogin();
    return { ok: true };
  });
  ipcMain.handle('gateway:status', async () => {
    if (!auth.isSignedIn()) return { ok: false, message: 'Sign in first.' };
    try {
      const res = await checkGatewayStatus(auth.clientConfig());
      return {
        ok: res.status === 'available',
        status: res.status,
        capabilities: res.capabilities,
        message:
          res.status === 'available'
            ? `Connected (HTTP: ${res.capabilities.http ? 'on' : 'off'}, Live: ${res.capabilities.live ? 'on' : 'off'}).`
            : 'The AI service is currently unavailable.',
      };
    } catch (e) {
      return { ok: false, message: gatewayErrText(e) };
    }
  });
  ipcMain.handle('usage:gateway-summary', async (_e, range: unknown) => {
    const r = (typeof range === 'object' && range !== null ? range : {}) as {
      from?: unknown;
      to?: unknown;
    };
    const params = {
      ...(typeof r.from === 'string' ? { from: r.from } : {}),
      ...(typeof r.to === 'string' ? { to: r.to } : {}),
    };
    try {
      const summary = await auth.call((base, token) => fetchGatewayUsage(base, token, params));
      return { ok: true, summary };
    } catch (e) {
      return { ok: false, error: gatewayErrText(e) };
    }
  });
  ipcMain.handle('usage:gateway-events', async (_e, opts: unknown) => {
    const limit = typeof opts === 'object' && opts !== null ? (opts as { limit?: unknown }).limit : 0;
    const params = typeof limit === 'number' && limit > 0 ? { limit: Math.min(limit, 100) } : {};
    try {
      const res = await auth.call((base, token) => fetchGatewayUsageEvents(base, token, params));
      return { ok: true, events: res.events, nextCursor: res.next_cursor };
    } catch (e) {
      return { ok: false, error: gatewayErrText(e) };
    }
  });
  ipcMain.handle('mics:list', () => mic.listDevices());

  const personal = (): PersonalDto => {
    const c = store.get();
    return {
      dictionary: c.dictionary,
      appTones: c.appTones,
      defaultTone: c.defaultTone,
      cleanupLevel: c.cleanupLevel,
      hindiOutput: c.hindiOutput,
      outputLanguage: c.outputLanguage,
      smartFormatting: c.smartFormatting,
      snippets: c.snippets,
      style: c.style,
      recentApps: c.app.recentApps,
    };
  };
  ipcMain.handle('personal:get', personal);
  ipcMain.handle('personal:set', (_e, patch: Partial<PersonalDto>) => {
    store.update((c) => {
      // migrateConfig re-validates everything, so a bad patch cannot corrupt the file.
      if (patch.dictionary) c.dictionary = patch.dictionary;
      if (patch.appTones) c.appTones = patch.appTones;
      if (patch.defaultTone) c.defaultTone = patch.defaultTone;
      if (patch.cleanupLevel) c.cleanupLevel = patch.cleanupLevel;
      if (patch.hindiOutput) c.hindiOutput = patch.hindiOutput;
      if (typeof patch.outputLanguage === 'string') c.outputLanguage = cleanLanguage(patch.outputLanguage);
      if (typeof patch.smartFormatting === 'boolean') c.smartFormatting = patch.smartFormatting;
      if (patch.snippets) c.snippets = patch.snippets;
      if (typeof patch.style === 'string') c.style = patch.style;
    });
    return personal();
  });

  // One-time call: samples are summarized and never stored.
  ipcMain.handle('style:learn', async (_e, samples: unknown) => {
    if (!hasAiAuth(svc)) return { ok: false, error: 'Sign in to AiMagic first.' };
    if (!Array.isArray(samples) || samples.some((s) => typeof s !== 'string'))
      return { ok: false, error: 'Add at least one writing sample.' };
    try {
      const client = makeCleanupClient(svc, 'dictation_cleanup');
      return { ok: true, style: await summarizeStyle(samples as string[], client) };
    } catch (e) {
      return { ok: false, error: classifyError(e) === 'other' ? errText(e) : friendlyMessage(e) };
    }
  });

  ipcMain.handle('personal:export', async () => {
    const r = await dialog.showSaveDialog({
      defaultPath: 'flow-personalization.json',
      filters: [{ name: 'JSON', extensions: ['json'] }],
    });
    if (r.canceled || !r.filePath) return { ok: false };
    await writeFile(r.filePath, JSON.stringify(exportPersonalization(store.get()), null, 2));
    return { ok: true };
  });

  ipcMain.handle('personal:import', async () => {
    const r = await dialog.showOpenDialog({
      properties: ['openFile'],
      filters: [{ name: 'JSON', extensions: ['json'] }],
    });
    const file = r.filePaths[0];
    if (r.canceled || !file) return { ok: false };
    try {
      if ((await stat(file)).size > 1_000_000) throw new Error('File is too large.');
      const next = importPersonalization(store.get(), JSON.parse(await readFile(file, 'utf8')));
      store.update((c) => Object.assign(c, { ...next, app: c.app }));
      return { ok: true, personal: personal() };
    } catch (e) {
      return { ok: false, error: errText(e) };
    }
  });
}

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on('second-instance', openApp);
  // Tray app: keep running when the settings window closes.
  app.on('window-all-closed', () => undefined);
  app.on('will-quit', () => {
    endMedia?.();
    stopSpeaking();
    uIOhook.stop();
  });
  void app.whenReady().then(() => {
    const dir = app.getPath('userData');
    const gateway = new GatewayVault(path.join(dir, 'gateway-session.bin'));
    const svc: Services = {
      store: new ConfigStore(path.join(dir, 'flow-config.json')),
      gateway,
      auth: new GatewaySessionManager(gateway, undefined, undefined, [DEFAULT_GATEWAY_URL]),
      mic: new MicCapture(),
      usage: new UsageStore(path.join(dir, 'usage.json')),
      history: new HistoryStore(path.join(dir, 'history.json')),
      memory: new MemoryStore(path.join(dir, 'memory.json')),
    };
    // Reminders that are due form a queue: the floating icon turns red, and hovering it shows them one by one.
    const watcher: ReminderWatcher = new ReminderWatcher(
      () => svc.memory.get(),
      () => new Date(),
      (fresh) => {
        debugLog('reminder-due', { count: fresh.length });
        if (svc.store.get().app.soundCues) svc.mic.cue('start');
        overlay.refreshPending();
      },
    );
    const overlay = new Overlay({
      mode: () => svc.store.get().app.overlay,
      savedPos: () => svc.store.get().app.overlayPos,
      savePos: (p) => svc.store.update((c) => (c.app.overlayPos = p)),
      onClick: openApp,
      pending: () => watcher.due().length,
      onHover: (on) => answers.peek(on),
    });
    svc.mic.onLevel = (v) => {
      overlay.level(v);
      if (settings && !settings.isDestroyed()) settings.webContents.send('mic:level', v);
    };
    // People who already use Flow do not need the first-run guide.
    if (
      !svc.store.get().app.guideDismissed &&
      (svc.history.list().length > 0 || svc.usage.current().totals.dictations > 0)
    )
      svc.store.update((c) => (c.app.guideDismissed = true));
    svc.mic.warm();
    const answers = new AnswerWindow(() => overlay.anchor(), {
      queue: () =>
        watcher.due().map((r) => ({
          id: r.id,
          text: r.text,
          when: formatWhen(new Date(r.snoozedUntil ?? r.due), new Date()),
        })),
      done: (id) => svc.memory.set(clearReminder(svc.memory.get(), id, new Date())),
      snooze: (id) => svc.memory.set(snoozeReminder(svc.memory.get(), id, new Date(), 10)),
    });
    // Load the answer card while the app is idle, so the first answer shows at once.
    setTimeout(() => answers.warm(), 2000).unref();
    const dictation = createDictation(svc, overlay, answers);
    svc.memory.onChange(() => {
      watcher.check();
      overlay.refreshPending();
      answers.refreshQueue();
    });
    // Windows can drop a floating window's z-order, mouse setting or screen without telling the app; set them right
    // again whenever the PC wakes, unlocks, or a display is added, removed or resized.
    const reassert = () => {
      overlay.reassert();
      answers.reassert();
    };
    // Wake the free-tier backend now, again on resume, and every 10 minutes while Flow runs. Failures are ignored.
    warmer.ping();
    setInterval(() => warmer.ping(), 10 * 60_000).unref();
    powerMonitor.on('resume', () => {
      warmer.ping();
      watcher.check();
      reassert();
    });
    powerMonitor.on('unlock-screen', reassert);
    screen.on('display-added', reassert);
    screen.on('display-removed', reassert);
    screen.on('display-metrics-changed', reassert);
    watcher.start();
    registerDebugRecord(svc, dictation);
    registerSettings(svc, overlay);
    ipcMain.handle('permissions:check', () => checkPermissions());
    ipcMain.on('permissions:open', (_e, name: string) => openPermissionSettings(name));

    const hotkey = createHotkeyHandler(
      {
        get state() {
          return dictation.state;
        },
        keyUp: () => dictation.keyUp(),
        keyDown: async () => {
          if (!requireSignIn(svc, overlay)) return;
          return dictation.keyDown();
        },
      },
      () => svc.store.get().app.mode,
      () => chordFor(svc.store.get().app.hotkey),
    );
    // Command Mode: hold the shortcut, say what to do, and the selected text is rewritten.
    const commandKey = createHotkeyHandler(
      {
        get state() {
          return dictation.state;
        },
        keyUp: () => dictation.keyUp(),
        keyDown: async () => {
          if (!requireSignIn(svc, overlay)) return;
          return dictation.keyDown('command');
        },
      },
      () => 'hold',
      () => commandChordFor(svc.store.get().app.commandHotkey),
      Date.now,
      { latch: false },
    );
    // Ask: press the shortcut with text selected and that text is the question; with nothing selected, hold it and
    // ask by voice. The answer appears in a popup.
    const askKey = createHotkeyHandler(
      {
        get state() {
          return dictation.state;
        },
        keyUp: () => dictation.keyUp(),
        keyDown: async () => {
          if (!requireSignIn(svc, overlay)) return;
          return dictation.keyDown('ask');
        },
      },
      () => 'hold',
      () => commandChordFor(svc.store.get().app.askHotkey),
      Date.now,
      { latch: false },
    );
    // "Test my key": for a few seconds after the user asks, report only the dictation hotkey's own
    // press and release timing to the Settings window, so it can tell whether the key can be held.
    const reportKey = (code: number, type: 'down' | 'up') => {
      if (Date.now() > keyTestUntil || code !== chordFor(svc.store.get().app.hotkey).key) return;
      if (settings && !settings.isDestroyed())
        settings.webContents.send('keytest:event', { type, at: Date.now() });
    };
    ipcMain.handle('keytest:start', () => {
      keyTestUntil = Date.now() + 20_000;
    });
    uIOhook.on('keydown', (e) => {
      reportKey(e.keycode, 'down');
      const mods = { ctrl: e.ctrlKey, alt: e.altKey, shift: e.shiftKey, meta: e.metaKey };
      hotkey.down(e.keycode, mods);
      commandKey.down(e.keycode, mods);
      askKey.down(e.keycode, mods);
    });
    uIOhook.on('keyup', (e) => {
      reportKey(e.keycode, 'up');
      hotkey.up(e.keycode);
      commandKey.up(e.keycode);
      askKey.up(e.keycode);
    });
    uIOhook.start();

    ipcMain.handle('links:open-external', async (event, value: unknown) => {
      if (!settings || event.sender !== settings.webContents) return false;
      if (typeof value !== 'string' || value.length > 2048) return false;
      try {
        const url = new URL(value);
        if (!['http:', 'https:', 'mailto:'].includes(url.protocol) || url.username || url.password) return false;
        await shell.openExternal(url.href);
        return true;
      } catch {
        return false;
      }
    });
    ipcMain.handle('update:get', () => getUpdateStatus());
    ipcMain.handle('update:check', () => checkForUpdatesNow());
    ipcMain.handle('update:install', () => installUpdateNow());
    onUpdateStatus((s) => {
      if (settings && !settings.isDestroyed()) settings.webContents.send('update:status', s);
    });
    createTray(dictation);
    startAutoUpdate();
    overlay.refresh(); // briefly shows the idle icon; the renderer fades it after inactivity
    signedInNow = () => svc.auth.isSignedIn();
    // Restore the saved session and refresh it quietly. No valid session: the sign-in window comes first.
    void resolveStartup(svc.auth).then((outcome) => {
      if (outcome === 'sign-in') openLogin();
    });
  });
}
