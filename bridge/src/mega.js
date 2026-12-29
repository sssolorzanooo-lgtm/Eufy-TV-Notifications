"use strict";

/*
 * Experimental Eufy Mega adapter backed by @mega-yfue/eufy-sdk (Apache-2.0).
 *
 * Bundled separately into mega.js (target: node24) so main.js stays compatible
 * with 32-bit Android boxes running Node 18. Only loaded when the user enables
 * "Experimental Add Devices" on a 64-bit device running Node 24+.
 */

const fs = require("node:fs");
const path = require("node:path");
const { EufyMega, FileSessionStore, FileFcmStore, LoginStatus } = require("@mega-yfue/eufy-sdk");

const SDK_VERSION = "0.8.0";

function createMegaBackend({ send, writeFrame, log, setState, T_VIDEO, T_AUDIO }) {
    let client = null;
    let config = null;
    let retryTimer = null;
    let retryDelayMs = 30_000;
    let closed = false;
    let live = null; // { serial, requestedAt, abort, stream, started, config, audioMode, loggedAudioDrop, loggedCodec }
    let pushUp = false;
    let eventsUp = false;
    const stationsUp = new Set();
    const deviceNames = new Map();

    function makeLogger() {
        return {
            debug: (msg, ...args) => {
                if (config && config.debug) log("debug", formatLog(msg, args));
            },
            info: (msg, ...args) => log("info", formatLog(msg, args)),
            warn: (msg, ...args) => log("warn", formatLog(msg, args)),
            error: (msg, ...args) => log("error", formatLog(msg, args)),
        };
    }

    function formatLog(msg, args) {
        if (!args || !args.length) return `[mega] ${msg}`;
        const tail = args.map((a) => {
            if (a instanceof Error) return a.message;
            if (typeof a === "object" && a !== null) {
                try { return JSON.stringify(a); } catch (_) { return String(a); }
            }
            return String(a);
        }).join(" ");
        return `[mega] ${msg} ${tail}`;
    }

    function updateEventsHealth(notify = true) {
        const up = pushUp || stationsUp.size > 0;
        if (up === eventsUp) return;
        eventsUp = up;
        if (notify) send({ ev: "push", connected: up, push: pushUp, homebases: stationsUp.size });
    }

    function isAuthProblem(err) {
        const text = `${err && err.name} ${err && err.message} ${err && err.code}`;
        return /password|credential|account|unauthori[sz]ed|26006|26050|26052|100028|login fail|invalid.*email/i.test(text);
    }

    function scheduleRetry() {
        if (closed) return;
        clearTimeout(retryTimer);
        const delay = retryDelayMs;
        retryDelayMs = Math.min(retryDelayMs * 2, 5 * 60_000);
        retryTimer = setTimeout(() => reconnect(), delay);
    }

    function onConnectionError(err) {
        const message = (err && err.message) || String(err);
        if (isAuthProblem(err)) {
            clearTimeout(retryTimer);
            setState("login_failed", { message });
        } else {
            setState("disconnected", { message, retryInSeconds: Math.round(retryDelayMs / 1000) });
            scheduleRetry();
        }
    }

    function emitEvent(sn, type) {
        if (!sn) return;
        const name = deviceNames.get(sn) || sn;
        send({ ev: "event", type, serial: sn, name, at: Date.now() });
    }

    function wire(e) {
        e.on("pushConnect", () => {
            pushUp = true;
            log("info", "[mega] Push connected");
            updateEventsHealth();
        });
        e.on("pushDisconnect", () => {
            pushUp = false;
            log("info", "[mega] Push disconnected");
            updateEventsHealth();
        });
        e.on("p2pConnect", (stationSn) => {
            stationsUp.add(stationSn);
            send({ ev: "station", serial: stationSn, name: deviceNames.get(stationSn) || stationSn, connected: true });
            updateEventsHealth();
        });
        e.on("p2pClose", (stationSn, reason) => {
            stationsUp.delete(stationSn);
            send({ ev: "station", serial: stationSn, name: deviceNames.get(stationSn) || stationSn, connected: false });
            log("info", `[mega] P2P closed for ${stationSn}: ${reason}`);
            updateEventsHealth();
        });
        e.on("deviceAdded", (d) => {
            log("info", `[mega] Device added: ${d.model} ${d.sn} (${d.deviceClass})`);
            sendDevices().catch(() => {});
        });
        e.on("deviceRemoved", (d) => {
            log("info", `[mega] Device removed: ${d.model} ${d.sn}`);
            sendDevices().catch(() => {});
        });

        e.on("motion", (ev) => emitEvent(ev && ev.deviceSn, "motion"));
        e.on("personDetected", (ev) => emitEvent(ev && ev.deviceSn, "person"));
        e.on("strangerDetected", (ev) => emitEvent(ev && ev.deviceSn, "person"));
        e.on("doorbellPress", (ev) => emitEvent(ev && ev.deviceSn, "ring"));

        e.on("sessionExpired", (err) => {
            const msg = (err && err.message) || "Session expired";
            log("warn", `[mega] Session expired (contended=${!!(err && err.contended)}, retryAfterMs=${err && err.retryAfterMs}): ${msg}`);
            clearTimeout(retryTimer);
            setState("login_failed", { message: msg });
        });
        e.on("error", (err) => {
            log("warn", `[mega] Error: ${(err && err.message) || err}`);
        });
    }

    async function handleLoginResult(result) {
        if (!result) throw new Error("Empty login result from @mega-yfue/eufy-sdk");
        if (result.status === LoginStatus.Ok) {
            retryDelayMs = 30_000;
            clearTimeout(retryTimer);
            updateEventsHealth(false);
            setState("connected", { push: eventsUp });
            setTimeout(() => {
                sendDevices().catch((e) => log("warn", `[mega] Initial device list failed: ${e && e.message}`));
            }, 2500);
            return;
        }
        if (result.status === LoginStatus.TwoFactor) {
            log("info", `[mega] 2FA required via ${result.method || "email"}`);
            setState("need_code");
            return;
        }
        if (result.status === LoginStatus.Captcha) {
            log("info", `[mega] Captcha required (retry=${!!result.retry})`);
            setState("need_captcha", {
                id: "mega",
                image: String(result.image || "").split(",").pop(),
            });
            return;
        }
        throw new Error(`Unexpected login status: ${result.status}`);
    }

    async function login(nextConfig) {
        closed = false;
        config = nextConfig;
        clearTimeout(retryTimer);
        setState("connecting");
        stationsUp.clear();
        pushUp = false;
        eventsUp = false;

        if (client) {
            const old = client;
            client = null;
            old.removeAllListeners();
            try { await old.disconnect(); } catch (_) { /* ignore */ }
        }

        fs.mkdirSync(config.persistentDir, { recursive: true });
        const sessionPath = path.join(config.persistentDir, "session.json");
        const pushPath = path.join(config.persistentDir, "push.json");
        const countryCode = String(config.country || "US").trim().toUpperCase() || "US";

        log("info", `[mega] Initializing @mega-yfue/eufy-sdk ${SDK_VERSION} (countryCode=${countryCode}, dir=${config.persistentDir})`);

        client = new EufyMega({
            email: config.username,
            password: config.password,
            countryCode,
            store: new FileSessionStore(sessionPath),
            pushStore: new FileFcmStore(pushPath),
            autoRealtime: true,
            logger: makeLogger(),
            noBroadcast: false,
            sessionPerCamera: true,
        });
        wire(client);

        const result = await client.login();
        await handleLoginResult(result);
    }

    async function verify(code) {
        if (!client) return;
        setState("connecting");
        try {
            const result = await client.submitVerifyCode(String(code || "").trim());
            await handleLoginResult(result);
        } catch (e) {
            onConnectionError(e);
        }
    }

    async function captcha(_id, code) {
        if (!client) return;
        setState("connecting");
        try {
            const result = await client.solveCaptcha(String(code || "").trim());
            await handleLoginResult(result);
        } catch (e) {
            onConnectionError(e);
        }
    }

    async function reconnect() {
        if (closed || !config) return;
        try {
            await login(config);
        } catch (e) {
            onConnectionError(e);
        }
    }

    async function sendDevices() {
        if (!client) return;
        const startedAt = Date.now();
        const devices = await client.getDevices();
        const cameras = [];
        for (const d of devices) {
            const label = d.name || d.model || d.sn;
            deviceNames.set(d.sn, label);
            if (d.deviceClass !== "camera") {
                log("info", `[mega] Skipping non-camera ${d.model} ${d.sn} (class=${d.deviceClass})`);
                continue;
            }
            let isDoorbell = false;
            let caps = [];
            try {
                const dev = await client.getDevice(d.sn);
                if (dev) {
                    isDoorbell = dev.has("doorbell");
                    caps = Array.isArray(dev.capabilities) ? dev.capabilities.slice(0, 12) : [];
                }
            } catch (e) {
                log("warn", `[mega] getDevice(${d.sn}) failed during listing: ${e && e.message}`);
            }
            log("info", `[mega] Discovered camera: "${label}" model=${d.model} sn=${d.sn} station=${d.stationSn || d.sn} doorbell=${isDoorbell} caps=[${caps.join(",")}]`);
            cameras.push({
                serial: d.sn,
                name: label,
                model: d.model || "",
                station: d.stationSn || d.sn,
                doorbell: isDoorbell,
            });
        }
        log("info", `[mega] Device refresh returned ${cameras.length} camera(s) of ${devices.length} device(s) in ${Date.now() - startedAt} ms`);
        send({ ev: "devices", list: cameras });
    }

    function clearLive(serial, why, emitStop) {
        if (!live || (serial && live.serial !== serial)) return;
        const current = live;
        live = null;
        try { current.abort && current.abort.abort(); } catch (_) { /* ignore */ }
        try { current.stream && current.stream.stop(); } catch (_) { /* ignore */ }
        if (emitStop) send({ ev: "live_stop", serial: current.serial, why: why || "stopped" });
    }

    async function startLive(serial) {
        if (!client) {
            send({ ev: "live_error", serial, message: "Not signed in" });
            return;
        }
        if (live && live.serial === serial) {
            if (live.started && live.config) {
                send({
                    ev: "live_start",
                    serial,
                    codec: live.config.codec,
                    width: live.config.width,
                    height: live.config.height,
                    fps: 15,
                    audio: live.audioMode,
                });
            }
            return;
        }
        if (live) clearLive(live.serial, "switched", true);

        const abort = new AbortController();
        const session = {
            serial,
            requestedAt: Date.now(),
            abort,
            stream: null,
            started: false,
            config: null,
            audioMode: "aac",
            loggedAudioDrop: false,
            loggedCodec: false,
        };
        live = session;
        log("info", `[mega] Starting livestream for ${serial}`);

        try {
            const dev = await client.getDevice(serial);
            if (live !== session || abort.signal.aborted) return;
            const cam = dev && typeof dev.camera === "function" ? dev.camera() : undefined;
            if (!cam || typeof cam.live !== "function") {
                throw new Error(`Device ${serial} (${(dev && dev.modelName) || "unknown"}) does not expose live video in @mega-yfue/eufy-sdk`);
            }
            const stream = await cam.live({ signal: abort.signal });
            if (live !== session || abort.signal.aborted) {
                try { stream && stream.stop(); } catch (_) { /* ignore */ }
                return;
            }
            session.stream = stream;

            stream.on("video-config", (cfg) => {
                if (live !== session) return;
                session.config = {
                    codec: cfg.codec,
                    width: cfg.width || 0,
                    height: cfg.height || 0,
                };
                log("info", `[mega] Livestream ${serial} video-config: ${cfg.codec} ${cfg.width}x${cfg.height}`);
            });

            stream.on("video", (frame) => {
                if (live !== session) return;
                if (!frame || !frame.data || frame.data.length === 0) return;
                if (frame.codec === "av1") {
                    if (!session.loggedCodec) {
                        session.loggedCodec = true;
                        log("warn", `[mega] Livestream ${serial} returned unsupported codec: av1`);
                    }
                    clearLive(serial, "unsupported_codec", false);
                    send({ ev: "live_error", serial, message: "Unsupported video codec (AV1)" });
                    return;
                }
                const codec = frame.codec === "h265" ? "h265" : "h264";
                if (!session.started) {
                    session.started = true;
                    const width = (session.config && session.config.width) || frame.width || 0;
                    const height = (session.config && session.config.height) || frame.height || 0;
                    session.config = { codec, width, height };
                    log("info", `[mega] Livestream ${serial} first frame after ${Date.now() - session.requestedAt} ms: ${codec} ${width}x${height} keyframe=${!!frame.keyframe}`);
                    send({
                        ev: "live_start",
                        serial,
                        codec,
                        width,
                        height,
                        fps: 15,
                        audio: session.audioMode,
                    });
                }
                writeFrame(T_VIDEO, frame.data);
            });

            stream.on("audio", (frame) => {
                if (live !== session || !frame || !frame.data || frame.data.length === 0) return;
                if (frame.codec === "aac-lc") {
                    if (session.started) writeFrame(T_AUDIO, frame.data);
                } else if (!session.loggedAudioDrop) {
                    session.loggedAudioDrop = true;
                    session.audioMode = "none";
                    log("info", `[mega] Dropping unsupported audio codec for ${serial}: ${frame.codec}`);
                }
            });

            stream.on("budget", (notice) => {
                if (live !== session) return;
                try { notice.extend(); } catch (_) { /* ignore */ }
            });

            stream.on("stop", (reason) => {
                if (live !== session) return;
                log("info", `[mega] Livestream ${serial} stopped: ${reason || "stopped"}`);
                live = null;
                send({ ev: "live_stop", serial, why: reason || "stopped" });
            });

            stream.on("error", (err) => {
                if (live !== session) return;
                const message = (err && err.message) || String(err);
                log("warn", `[mega] Livestream ${serial} error: ${message}`);
                live = null;
                try { stream.stop(); } catch (_) { /* ignore */ }
                send({ ev: "live_error", serial, message });
            });
        } catch (e) {
            if (live !== session) return;
            live = null;
            if (abort.signal.aborted) return;
            const message = (e && e.message) || String(e);
            log("warn", `[mega] Failed to start livestream for ${serial}: ${message}`);
            send({ ev: "live_error", serial, message });
        }
    }

    async function stopLive(serial) {
        if (!live || live.serial !== serial) return;
        clearLive(serial, "stopped", true);
    }

    function isConnected() {
        return !!(client && client.loggedIn);
    }

    async function shutdown() {
        closed = true;
        clearTimeout(retryTimer);
        if (live) clearLive(live.serial, "shutdown", false);
        if (client) {
            const old = client;
            client = null;
            old.removeAllListeners();
            try { await old.disconnect(); } catch (_) { /* ignore */ }
        }
    }

    return {
        login,
        verify,
        captcha,
        sendDevices,
        startLive,
        stopLive,
        reconnect,
        isConnected,
        shutdown,
        version: SDK_VERSION,
    };
}

module.exports = { createMegaBackend, SDK_VERSION };
