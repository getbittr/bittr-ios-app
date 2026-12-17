#!/usr/bin/env node
// Local HTTP helper for Maestro flows — receives text and puts it on the
// device clipboard: the booted iOS Simulator, or an Android emulator via
// the debug build's DebugClipboardReceiver.
//
// Maestro's GraalJS sandbox forbids Java interop, so JS scripts can't shell
// out directly, and Maestro has no command to set the device clipboard (its
// `copyTextFrom` only fills Maestro's own `maestro.copiedText` variable, not
// the OS pasteboard). This server bridges the gap so flows can exercise the
// real in-app "Paste" button. Mirrors push_server.js.
//
// The text goes on the Mac's clipboard too. With Simulator's "Automatically
// Sync Pasteboard" on, the simulator mirrors the Mac's clipboard, and on
// Xcode 27 `xcrun simctl pbcopy` alone leaves it unchanged. So during a run,
// the Mac clipboard holds whatever the flows paste. When the helper stops, the
// Mac clipboard gets back the text it held before, unless it was copied over.
//
// Run once before testing:
//   node shared/flows/scripts/clipboard_server.js                                  # iOS
//   BITTR_CLIPBOARD_PLATFORM=android node shared/flows/scripts/clipboard_server.js # Android
//
// Maestro flows POST the text to put on the clipboard to
// http://localhost:8889/clipboard with the raw text in the body.
// GET http://localhost:8889/clipboard returns what is on the clipboard now.
//
// Android mode: `adb shell` may not use the clipboard on modern Android, so the
// text goes to the debug-only receiver in the app, base64-encoded:
//   adb shell am broadcast -a com.bittr.android.DEBUG_CLIPBOARD_SET -p <package> --es text_b64 <base64>
// The package defaults to com.bittr.android.regtest (BITTR_CLIPBOARD_ANDROID_PACKAGE);
// set ANDROID_SERIAL to pick a device when more than one is attached.

const http = require('http');
const { spawnSync } = require('child_process');

const PORT = 8889;
const PLATFORM = (process.env.BITTR_CLIPBOARD_PLATFORM || process.env.BITTR_PUSH_PLATFORM || 'ios').toLowerCase();
const ANDROID_PACKAGE = process.env.BITTR_CLIPBOARD_ANDROID_PACKAGE || 'com.bittr.android.regtest';

function broadcastAndroid(action, extraArgs) {
    const args = ['shell', 'am', 'broadcast', '-a', action, '-p', ANDROID_PACKAGE, ...extraArgs];
    const result = spawnSync('adb', args);
    const stdout = result.stdout?.toString() ?? '';
    // `am broadcast` prints e.g. `Broadcast completed: result=-1, data="aGVsbG8="`.
    const data = /data="([^"]*)"/.exec(stdout);
    return {
        ok: result.status === 0 && /result=-1/.test(stdout),
        status: result.status,
        data: data ? data[1] : null,
        stderr: (result.stderr?.toString() ?? '') + (result.status === 0 ? '' : stdout),
    };
}

function setAndroid(text) {
    const encoded = Buffer.from(text, 'utf8').toString('base64');
    return broadcastAndroid('com.bittr.android.DEBUG_CLIPBOARD_SET', ['--es', 'text_b64', encoded]);
}

function getAndroid() {
    const result = broadcastAndroid('com.bittr.android.DEBUG_CLIPBOARD_GET', []);
    return { ...result, text: result.data == null ? '' : Buffer.from(result.data, 'base64').toString('utf8') };
}

// How long to wait for the simulator's clipboard to show the text.
const VERIFY_TIMEOUT_MS = 2000;
const VERIFY_INTERVAL_MS = 100;

let savedMacClipboard = null;
let lastCopiedText = null;

function run(command, args, input) {
    const result = spawnSync(command, args, { input });
    return {
        ok: result.status === 0,
        status: result.status,
        stdout: result.stdout?.toString() ?? '',
        stderr: result.error?.message ?? result.stderr?.toString() ?? ''
    };
}

async function setIos(text) {
    if (savedMacClipboard === null) {
        const before = run('pbpaste', []);
        if (before.ok) savedMacClipboard = before.stdout;
    }

    // The Mac's clipboard reaches the simulator through Simulator's pasteboard sync.
    const mac = run('pbcopy', [], text);
    if (mac.ok) lastCopiedText = text;
    else console.warn('pbcopy failed, relying on simctl pbcopy:', mac.stderr);

    // `xcrun simctl pbcopy booted` reads the clipboard contents from stdin.
    // It covers setups with the pasteboard sync turned off.
    const simulator = run('xcrun', ['simctl', 'pbcopy', 'booted'], text);
    if (!simulator.ok) return { ok: false, step: 'simctl pbcopy', status: simulator.status, stderr: simulator.stderr };

    // Confirm the app will actually paste this text, so a failed copy fails here.
    const deadline = Date.now() + VERIFY_TIMEOUT_MS;
    while (true) {
        const current = getIos();
        if (!current.ok) return { ok: false, step: 'simctl pbpaste', status: current.status, stderr: current.stderr };
        if (current.text === text) return { ok: true, stderr: simulator.stderr };
        if (Date.now() >= deadline) return { ok: false, step: 'verify', found: current.text.slice(0, 80), stderr: simulator.stderr, macStderr: mac.ok ? undefined : mac.stderr };
        await new Promise((resolve) => setTimeout(resolve, VERIFY_INTERVAL_MS));
    }
}

function getIos() {
    const result = run('xcrun', ['simctl', 'pbpaste', 'booted']);
    return { ok: result.ok, status: result.status, text: result.stdout, stderr: result.stderr };
}

function restoreMacClipboard() {
    if (savedMacClipboard === null || run('pbpaste', []).stdout !== lastCopiedText) return;
    run('pbcopy', [], savedMacClipboard);
    console.log('gave the Mac clipboard back its earlier text');
}

for (const signal of ['SIGINT', 'SIGTERM']) {
    process.on(signal, () => {
        restoreMacClipboard();
        process.exit(0);
    });
}

function respond(res, status, body) {
    res.writeHead(status, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify(body));
}

http.createServer((req, res) => {
    if (req.url !== '/clipboard' || (req.method !== 'POST' && req.method !== 'GET')) {
        res.writeHead(404);
        res.end('only POST /clipboard and GET /clipboard are supported');
        return;
    }
    if (req.method === 'GET') {
        const result = PLATFORM === 'android' ? getAndroid() : getIos();
        res.writeHead(result.ok ? 200 : 500, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: result.ok, text: result.text, stderr: result.stderr }));
        return;
    }
    let body = '';
    req.on('data', (chunk) => { body += chunk; });
    req.on('end', async () => {
        try {
            const result = PLATFORM === 'android' ? setAndroid(body) : await setIos(body);
            if (!result.ok && PLATFORM === 'android') {
                console.error('setting the android clipboard failed:', result.stderr);
                respond(res, 500, { ok: false, status: result.status, stderr: result.stderr });
                return;
            }
            if (!result.ok) {
                const detail = result.step === 'verify'
                    ? `clipboard doesn't hold the text after ${VERIFY_TIMEOUT_MS}ms; found: ${JSON.stringify(result.found)}${result.macStderr === undefined ? '' : `; pbcopy failed: ${result.macStderr}`}`
                    : result.stderr;
                console.error(`setting the iOS clipboard failed at ${result.step}:`, detail);
                if (result.step === 'verify') console.error('restarting the simulator (Device → Restart) usually fixes this');
                respond(res, 500, result);
                return;
            }
            console.log(PLATFORM === 'android'
                ? `copied ${body.length}-byte string to the android clipboard`
                : `copied ${body.length}-byte string to the Mac and booted simulator clipboards`);
            respond(res, 200, { ok: true, stderr: result.stderr });
        } catch (err) {
            console.error('handler error:', err);
            res.writeHead(500);
            res.end(String(err));
        }
    });
}).listen(PORT, '127.0.0.1', () => {
    console.log(`maestro clipboard helper listening on http://127.0.0.1:${PORT}/clipboard`);
    console.log(PLATFORM === 'android'
        ? `forwarding to: adb shell am broadcast -a com.bittr.android.DEBUG_CLIPBOARD_SET -p ${ANDROID_PACKAGE}`
        : 'forwarding to: pbcopy and xcrun simctl pbcopy booted, then verifying with xcrun simctl pbpaste booted');
});
