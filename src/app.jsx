// OcuBea WebUI — entry point.
//
// Preact + htm, bundled by esbuild into the single index.html the phone
// serves. No JSX transform, so the source stays readable as tagged templates.

import { createElement, render } from 'preact';
import { useCallback, useEffect, useRef, useState } from 'preact/hooks';
import htm from 'htm';
import Hls from 'hls.js';
import {
  mdiVideo,
  mdiCamera,
  mdiCog,
  mdiCellphone,
  mdiApi,
  mdiChartLine,
  mdiFolder,
  mdiHistory,
  mdiDownload,
  mdiDelete,
  mdiPlay,
  mdiStop,
  mdiRefresh,
  mdiImage,
  mdiFocusAuto,
  mdiMagnifyPlus,
  mdiShield,
  mdiRecordCircle,
  mdiTranslate,
  mdiClose,
  mdiCheck,
  mdiAlert,
  mdiEye,
  mdiCameraIris,
  mdiCameraSwitch,
  mdiTimer,
  mdiTune,
  mdiFlash,
  mdiLightbulb,
  mdiVolumeHigh,
  mdiVolumeOff,
  mdiWeatherNight,
  mdiPulse,
  mdiFullscreen,
  mdiOpenInNew,
  mdiMusicNote,
  mdiMusicNoteOff,
  mdiCameraOff,
} from '@mdi/js/mdi.js';

import {
  bytes,
  api,
  get,
  setSetting,
  ptz,
  setToken,
  getToken,
  clipOnFile,
  recordNow,
  stopClipRecording,
  clipRecordingState,
  focus,
  setAudioCodec,
  withToken,
  hlsProfile,
  setHlsProfile,
  clearClips,
  pruneClips,
  t,
  uptime,
  LANG as T_LANG,
} from './state.js';
import { hlsMessage } from './hlsmsg.js';

// A visible, on-page log. Silent failures are how a black rectangle survives a
// reload, so anything worth knowing lands here as well as in the console.
const log = (msg) => {
  console.log(msg);
  let el = document.getElementById('ocubeaLog');
  if (!el) {
    el = document.createElement('pre');
    el.id = 'ocubeaLog';
    el.style.cssText =
      'margin:8px 16px;padding:8px;background:#161b22;border:1px solid #30363d;' +
      'border-radius:8px;color:var(--dim,#8b949e);font:11px/1.4 monospace;white-space:pre-wrap';
    document.body.appendChild(el);
  }
  const line = new Date().toISOString().slice(11, 19) + '  ' + msg;
  el.textContent = (el.textContent + '\n' + line).split('\n').slice(-14).join('\n');
};

// htm.bind must receive a real component context (Preact's), not null: the
// bound template resolves tags through it. Binding null gives
// "TypeError: r.apply is not a function" on the first render and nothing mounts.
const html = htm.bind(/** @type {any} */ (createElement));

const Icon = ({ path, class: cls = '' }) => html`
  <svg class=${cls} viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
    <path d=${path} />
  </svg>
`;

const TopTabs = ({ activeTab, goTab, t }) => html`
  <nav class="top-tabs" aria-label="Sections">
    ${[
      ['live', mdiVideo, 'live'],
      ['controls', mdiCog, 'controls'],
      ['timeline', mdiHistory, 'timeline'],
      ['clips', mdiFolder, 'clips'],
      ['device', mdiCellphone, 'device'],
      ['api', mdiApi, 'api'],
      ['prof', mdiChartLine, 'performance'],
    ].map(
      ([id, path, key]) =>
        html` <button
          class=${'tab' + (activeTab === id ? ' active' : '')}
          onClick=${() => goTab(id)}
          title=${t(key)}
          aria-label=${t(key)}
        >
          <${Icon} path=${path} /><span class="sr">${t(key)}</span>
        </button>`,
    )}
  </nav>
`;

// ── option lists ────────────────────────────────────────────────────────────
// Values are the strings the phone accepts on /settings/<name>?set=…, not
// labels. Every one of these was measured against a live Sony F3311: the
// effect names come from the old UI's select, the resolutions from what
// status.json reports back.
const EFFECTS = [
  ['none', 'effectNone'],
  ['mono', 'effectMono'],
  ['negative', 'effectNegative'],
  ['sepia', 'effectSepia'],
  ['night', 'effectNight'],
];

const QUALITIES = [
  ['0', '320×240 (QVGA)'],
  ['1', '640×480 (VGA)'],
  ['2', '1280×720 (HD)'],
  ['3', '1920×1080 (FullHD)'],
];

// status.json reports a resolution as "320x240"; the select sends an index.
// Without this the dropdown always showed the first entry on a phone that was
// actually streaming 1080p.
export const qualityKey = (res) => {
  const map = { '320x240': '0', '640x480': '1', '1280x720': '2', '1920x1080': '3' };
  return map[String(res || '').toLowerCase()] || '0';
};

// Built from what the phone actually reports, not a fixed list. Measured on
// two phones: one answers
//   available: aac=true opus=false amrnb=false flac=true default=aac
// so offering opus there gets {"error":"this device cannot encode opus"}. The
// list is a presentation default; AudioCodecs() below overrides it from
// status.json's "available" string on every poll.
const ALL_CODECS = [
  ['none', 'noAudio'],
  ['aac', 'audioAac'],
  ['opus', 'audioOpus'],
  ['amrnb', 'audioAmr'],
  ['flac', 'audioFlac'],
  ['wav', 'audioWav'],
];

// "aac=true opus=false amrnb=false flac=true default=aac" -> ids the phone
// said yes to. Unknown ids are kept: a phone that reports a codec this build
// has no label for still gets it offered under its raw name rather than
// silently losing it.
const AudioCodecs = (available) => {
  if (!available) return ALL_CODECS;
  const yes = new Set(
    String(available)
      .split(/\s+/)
      .map((p) => p.split('='))
      .filter((kv) => kv[1] === 'true')
      .map((kv) => kv[0]),
  );
  if (!yes.size) return ALL_CODECS;
  const listed = ALL_CODECS.filter(([id]) => id === 'none' || yes.has(id));
  for (const id of yes) {
    if (!listed.some(([k]) => k === id)) listed.push([id, id]);
  }
  return listed;
};

// These two are not in status.json, so the slider shows what was last set.
// They are written on every input event, so a reload always starts from the
// phone's value once the user touches them.
// i18n key suffix per protocol value. Written out rather than derived: a
// derivation that misses renders the raw key, which is visible in the picker and
// invisible in the audit, and these four are the only values that exist.
const ORIENT_LABELS = {
  landscape: 'orientLandscape',
  portrait: 'orientPortrait',
  upsidedown: 'orientUpsidedown',
  upsidedown_portrait: 'orientUpsidePortrait',
};

// pydroid-ipcam's own list, used only as a fallback when status.json carries no
// `avail`. The server is the authority: it validates against the same four, and a
// value it would refuse must not appear as an option here.
const ORIENTATIONS = ['landscape', 'portrait', 'upsidedown', 'upsidedown_portrait'];

const PRE_RECORD_DEFAULT = 2;
const MAX_CLIP_DEFAULT = 300;

// ── clip and recording bulk actions ─────────────────────────────────────────
// These used to be worked around here: prune and clear were called through
// clipOnFile() with the newest clip's name, because a bare POST came back 400
// "invalid clip name" and the buttons had to do something.
//
// The 400 was the wrong signal. clipsClear() and clipsPrune() never read the
// query string -- they iterate ClipStorage.list() and delete by retention rule
// -- so the name was only ever there to get past the check. It worked by
// accident: any list that happened to be non-empty kept these buttons alive,
// and an empty list made them inert. The real helpers live in state.js now,
// next to the rest of the wire layer, called bare.

// ── small building blocks ───────────────────────────────────────────────────
const Row = ({ label, children }) => html`
  <div class="row">
    <span>${label}</span>
    <div class="ctl">${children}</div>
  </div>
`;

const Slider = ({ value, min = 0, max = 100, step = 1, onInput, label, id }) => html`
  <input
    id=${id}
    type="range"
    min=${min}
    max=${max}
    step=${step}
    value=${value}
    aria-label=${label}
    onInput=${(e) => onInput(+e.target.value)}
  />
`;

// /hls/profile answers text, not JSON:
//   "profile=default segment_ms=250 keyframe_sec=0 sync=3 buffer=6"
// so the values are parsed out of it rather than fetched as an object.

// MJPEG compression quality.
//
// The select labelled "quality" in this UI is a resolution list, which collides
// with the API's `quality`, where it means JPEG quality. So the slider is named
// for what it changes rather than reusing either word: it moves compression, and
// it is live on every input event so a drag is felt immediately instead of after
// a release. 40..100 is the range the server actually applies -- below that a
// value is never used, and a slider spanning 0..100 would show numbers the
// encoder ignores.
const JpegQuality = ({ value, onInput }) => html`
    <${Row} label=${t('jpegQuality')}>
      <${Slider} id="jpeg-quality" min=${40} max=${100} step=${1}
        value=${value} label=${t('jpegQuality')} onInput=${onInput} />
      <input
        id="jpeg-quality-value"
        class="val num"
        type="number"
        min="40"
        max="100"
        step="1"
        value=${value}
        aria-label=${t('jpegQuality')}
        onChange=${(e) => {
          // Clamped to the slider's own range rather than to the server's. The
          // slider already refuses anything outside 40..100, so a field that
          // accepted 10 would let the two disagree about what is set.
          const typed = Math.max(40, Math.min(100, Math.round(+e.target.value || 0)));
          if (typed === value) return;
          onInput(typed);
        }}
      />
    </${Row}>
  `;

// Stream orientation, as pydroid-ipcam names it.
//
// These four strings are the library's own list, and the server validates
// against it, so the option values are taken from status.json's `avail` rather
// than hardcoded here: a hand-typed value the server refuses would leave the
// picker showing something the API will not take.
const Orientation = ({ value, options, onChange }) => html`
  <${Row} label=${t('orientation')}>
    <select id="orientation" class="ctl" value=${value} aria-label=${t('orientation')}
      onChange=${(e) => onChange(e.target.value)}>
      ${options.map((o) => html`<option value=${o} selected=${value === o}>${t(ORIENT_LABELS[o] || o)}</option>`)}
    </select>
  </${Row}>
`;

const HlsQuality = () => {
  const [p, setP] = useState(null);
  useEffect(() => {
    let dead = false;
    hlsProfile()
      .then((r) => {
        if (dead) return;
        const text = r.text || '';
        const kv = {};
        text.split(/\s+/).forEach((pair) => {
          const i = pair.indexOf('=');
          if (i > 0) kv[pair.slice(0, i)] = pair.slice(i + 1);
        });
        setP(kv);
      })
      .catch(() => {});
    return () => {
      dead = true;
    };
  }, []);
  // Not a <Row>: inside the big-button row a Row nests a second .row, which
  // made the outer row 841px wide inside an 798px parent -- the layout check
  // caught it as an overflow. As a direct flex item it shares the button grid.
  return html` <span
    class="badge"
    id="bHQ"
    title=${'segment_ms=' + (p && p.segment_ms) + ' keyframe_sec=' + (p && p.keyframe_sec)}
  >
    ${t('hlsQuality')}: ${p ? p.profile : t('off')}
  </span>`;
};

// The icon tile: one button language for optics, security, audio and
// recording. It replaces a Toggle that was defined here and never rendered:
// its empty body and emoji pair read as a mix of drawing styles rather than one
// control set, and it replaced the Field row that used to wrap each setting,
// which made every setting a full width labelled field stacked one per line.
//
// The caption is always rendered, not a tooltip: the icon alone is not self
// evident for "Odwróć kamery". It is var(--dim), about 5.5:1 on --panel, and
// it is what makes the row's rhythm readable. aria-label and title carry the
// same word so the accessible name does not depend on the visible text being
// read out, and the SVG is aria-hidden decoration.
//
// momentary: autofocus is a button, not a switch. Announcing aria-pressed on
// it would promise a state it does not have, so a momentary tile gets neither
// aria-pressed nor the !on flip.
const Tile = ({ id, on, onChange, label, icon, momentary }) => html`
  <button
    id=${id}
    class=${'tilebtn' + (on && !momentary ? ' on' : '')}
    onClick=${() => (momentary ? onChange() : onChange(!on))}
    aria-label=${label}
    title=${label}
    ...${momentary ? '' : html`aria-pressed=${on}`}
  >
    <${Icon} path=${icon} />
    <span class="cap" aria-hidden="true">${label}</span>
  </button>
`;

// ── live video ──────────────────────────────────────────────────────────────
// Owns the <img> (MJPEG) and the <video> (HLS); never both at once.
//
// hls.js used to be loaded as a separate <script src="/hls.min.js">. A 414 kB
// file that returns 200 can still leave window.Hls undefined when the engine
// does not run document scripts (Camoufox 152 headless does not, and it fires
// onload anyway, so the failure looks like a file problem). Bundled inline,
// there is no second file to load and nothing to go wrong.
// ── live audio ──────────────────────────────────────────────────────────────
// The phone has always produced audio: /audio.aac and /audio.wav carry real
// samples (measured: WAV RMS 304.9, peak 5113), and RTSP carries L16 PCM in
// h264_pcm.sdp. None of it reached the browser, because <img> cannot play a
// sound and the HLS <video> is muted and has no audio track to unmute.
//
// So the audio is a separate element fed by a separate stream, not something
// muxed into the picture. That is also why it works identically in MJPEG and in
// HLS mode: the two are independent, and adding audio to fMP4 would mean
// rewriting segments, not adding a tag.
//
// A bare <audio autoplay> is refused by every current browser unless it is
// muted, and unmuting without a gesture is refused too. So it starts muted,
// the user unmutes with a click, and that click is what satisfies the policy.
// A stream that cannot start is reported rather than left silent: autoplay
// rejection and a 4xx are different faults and the message says which.
function LiveAudio({ codec, enabled, running }) {
  const ref = useRef(null);
  const [on, setOn] = useState(false);
  const [err, setErr] = useState(null);

  // Refuse to open a stream the server is not offering, instead of requesting
  // one and rendering a dead player. `none` is the server's own word for it.
  const have = running && enabled && codec && codec !== 'none';

  // Whether the stream has actually produced sound yet, as opposed to whether
  // the user asked for it. The button shows the mute icon when audio is SILENT
  // and the speaker icon when it is PLAYING, so it has to read the element and
  // not the toggle's own state.
  //
  // Both of the bugs this replaced were the same mistake in opposite
  // directions. The button drew the muted glyph whenever `on` was false,
  // which it was on load and after every stop, even with audio audible. And
  // `audioState` printed "wyciszone" in exactly the moments audio was playing,
  // because it showed `on` rather than `el.paused`.
  const [playing, setPlaying] = useState(false);

  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    const report = () => setPlaying(!el.paused && !el.ended);
    // play/pause/ended fire on the element and are the only honest signal;
    // the toggle's state is a wish, not an observation.
    for (const ev of ['play', 'pause', 'ended', 'emptied']) {
      el.addEventListener(ev, report);
    }
    report();
    return () => {
      for (const ev of ['play', 'pause', 'ended', 'emptied']) {
        el.removeEventListener(ev, report);
      }
    };
  }, [have, codec]);

  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    if (!have) {
      // Dropping src is what actually stops the request; a paused element with
      // a src still holds the connection open on the phone's audio client.
      el.pause();
      el.src = '';
      el.load();
      setErr(null);
      return;
    }
    // The cache-buster is once, not per state change: /audio.aac is a live
    // stream, and re-requesting it restarts the encoder's client list.
    el.src = '/audio.' + codec + '?nocache=' + Date.now();
    // `preload="none"` on the element combined with load() then play() is what
    // produced AbortError. load() starts a fetch and play() interrupts it with
    // a second one; the browser cancels the first and the play promise rejects
    // with AbortError, which is what the user saw in the status line while the
    // audio was plainly audible. Assigning src and calling play() directly lets
    // the one fetch the element starts serve the play.
    const p = el.play();
    if (p && p.catch) {
      p.catch((e) => {
        setErr(
          e && e.name === 'NotAllowedError'
            ? 'audio: the browser blocked autoplay, press the speaker button'
            : 'audio: ' + (e && e.name ? e.name : 'the stream did not start'),
        );
      });
    }
  }, [have, codec]);

  // Keep the element's own state in step with the button, so a stream that
  // died on its own does not leave the button claiming it is on.
  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    if (on && el.paused) el.play().catch(() => setOn(false));
    if (!on && !el.paused) el.pause();
  }, [on]);

  return html` <div class="audio-row">
    <audio ref=${ref} preload="none"></audio>
    <button
      id="bAud"
      class=${'tgl' + (playing ? ' on' : '')}
      aria-label=${t('browserAudio')}
      aria-pressed=${playing}
      title=${t('browserAudio')}
      disabled=${!have}
      onClick=${() => setOn(!on)}
    >
      <${Icon}
        path=${playing ? mdiVolumeHigh : mdiVolumeOff}
        class=${playing ? 'spk-on' : 'spk-off'}
      />
    </button>
    <span class="dim" id="audioState">
      ${err ? err : have ? (playing ? t('audioOn') : t('audioMuted')) : t('audioOff')}
    </span>
  </div>`;
}

// ── fullscreen + external player ────────────────────────────────────────────
// Two buttons that live on the picture itself, because both act on the picture
// and a control the user has to scroll to is a control they will not find.
//
// Fullscreen goes through requestFullscreen rather than a CSS "cover the page"
// fake, for one reason: only the real API resizes the viewport, which is what
// makes a 4:3 MJPEG fill a landscape monitor instead of being letterboxed by
// the browser chrome. Safari on iOS only has the prefixed variants and its
// element has no allow attribute, so the fallback matters rather than being
// defensive noise. If neither API exists, the button says so instead of
// silently doing nothing.
//
// "Open externally" hands the stream to whatever the OS registered -- VLC,
// ffplay, an MPV instance, a second browser tab. The URL carries the token:
// with auth on, a player outside this page runs none of its JavaScript, so a
// bare /video would come back 401 and the user would blame the phone. The
// audio stream is offered too, because a player that can do both is the whole
// point of leaving the page.
function StreamControls({ boxRef, codec, enabled, running }) {
  const [msg, setMsg] = useState(null);

  const fs = async () => {
    const el = boxRef.current;
    // A null here means the caller forgot to bind the ref, and returning quietly
    // would make that indistinguishable from a browser refusing fullscreen. It
    // is the same class of bug this repo keeps finding: a control that does
    // nothing and reports nothing.
    if (!el) {
      setMsg(t('fullscreenNoTarget'));
      return;
    }
    const req =
      el.requestFullscreen ||
      el.webkitRequestFullscreen ||
      el.webkitEnterFullscreen ||
      el.msRequestFullscreen;
    if (!req) {
      setMsg(t('noFullscreen'));
      return;
    }
    try {
      await req.call(el);
      setMsg(null);
    } catch {
      // A refusal here is usually a permissions-policy or a missing user
      // activation, and it is invisible otherwise.
      setMsg(t('noFullscreen'));
    }
  };

  const ext = (path, label) => {
    const url = withToken(path);
    // A blank tab is opened first so the click is not lost to a popup blocker
    // while the URL is being assembled -- the navigation that follows is
    // same-tab-safe, but window.open(null) is not, on some engines.
    const w = window.open(url, '_blank', 'noopener');
    if (!w) setMsg(t('popupBlocked') + ' ' + label);
    else setMsg(null);
  };

  const haveAudio = running && enabled && codec && codec !== 'none';

  return html` <div class="streamctl">
    <button id="bFull" class="ico" onClick=${fs} title=${t('fullscreen')}>
      <${Icon} path=${mdiFullscreen} />
      <span class="sr">${t('fullscreen')}</span>
    </button>
    <button
      id="bExtV"
      class="ico"
      disabled=${!running}
      onClick=${() => ext('/video', 'video')}
      title=${t('openVideo')}
    >
      <${Icon} path=${mdiOpenInNew} />
      <span class="sr">${t('openVideo')}</span>
    </button>
    <button
      id="bExtA"
      class="ico"
      disabled=${!haveAudio}
      onClick=${() => ext('/audio.' + codec, 'audio')}
      title=${t('openAudio')}
    >
      <${Icon} path=${mdiMusicNote} />
      <span class="sr">${t('openAudio')}</span>
    </button>
    ${
      /* The message sat in a flex row of icon buttons with `gap`, so it had
               no width of its own and got clipped mid-sentence: "Przeglądarka
               zablokowała nowe ..." on the phone. Wrapping it onto its own line
               below the buttons is the fix; a `flex-wrap` on the row would have
               done the same, but the message is a consequence of the click rather
               than another control, so it belongs off the row.

               The `.dim` class alone did nothing about width -- it is a colour. */
      msg && html`<span class="dim streammsg">${msg}</span>`
    }
  </div>`;
}

function Stream({ mode, running, lowLatency, audioCodec, audioEnabled, rtspUrl }) {
  const imgRef = useRef(null);
  const vidRef = useRef(null);
  const hlsRef = useRef(null);
  const boxRef = useRef(null);
  const [hlsError, setHlsError] = useState(null);
  const [rtspCopied, setRtspCopied] = useState(false);

  // A demuxer that cannot parse our fMP4 init segment cannot be talked out of
  // it, so HLS will never produce a picture for this engine. Show MJPEG
  // instead — the one stream every engine renders — and say why, rather than
  // leaving a black rectangle with a raw hls.js error code on it.
  const fellBack = hlsError === 'hls_unplayable_mjpeg';
  const useMjpeg = mode === 'mjpeg' || fellBack;

  useEffect(() => {
    const img = imgRef.current;
    const vid = vidRef.current;
    if (!img || !vid) return;

    // An async IIFE, not an async callback: the warm-up below has to be awaited
    // *between* creating the Hls instance and handing it the source, and a
    // useEffect callback cannot be async (it would return a Promise where a
    // cleanup function is expected). `cancelled` is how the cleanup below stops
    // an in-flight warm-up from attaching a source to a destroyed instance.
    let cancelled = false;
    let fallbackTimer = null;

    const run = async () => {
      if (cancelled) return;
      // MJPEG: a plain <img> fed by a multipart endpoint. Stop it by dropping src.
      //
      // The cache-buster goes on ONCE, when there is no stream yet. Setting a
      // fresh /video?nocache=<timestamp> for every frame makes each one a
      // separate resource: the browser then has to open, tear down and re-open
      // the connection instead of holding one multipart stream, which is what
      // put a second of lag on MJPEG no matter what the low-latency switch said.
      // The old UI guarded this with `if (live.naturalWidth === 0)`.
      //
      // useMjpeg, not mode === 'mjpeg': it is also true once the HLS fallback has
      // fired, and this branch is what puts a picture up in that case.
      if (useMjpeg && running) {
        if (!img.naturalWidth) img.src = '/video?nocache=' + Date.now();
        return () => {
          img.src = '';
        };
      }
      img.src = '';

      if (mode !== 'hls' || !running) return;

      if (hlsRef.current) {
        hlsRef.current.destroy();
        hlsRef.current = null;
      }
      setHlsError(null);

      // hls.js 1.5.x raises mediaSourceRequiresReset when attachMedia() runs on a
      // <video> that still carries a src from a previous session, which is exactly
      // what happens when this effect re-runs on a mode or latency change. Clear
      // it and stop playback so attachMedia starts from a clean element.
      vid.removeAttribute('src');
      vid.load();

      if (!Hls.isSupported()) {
        // Old Android: H.264 in MSE may be missing. Say so instead of hanging.
        if (vid.canPlayType('application/vnd.apple.mpegurl')) vid.src = '/hls.m3u8';
        else setHlsError('hls_unsupported_mse');
        return;
      }

      const hls = new Hls({
        // Latency here is set by the SERVER, not by this flag. /hls/profile
        // answers `segment_ms=250 sync=3 buffer=6` and the playlist carries no
        // EXT-X-PART or EXT-X-SERVER-CONTROL, so this is ordinary HLS: a client
        // cannot start a segment until the muxer closes it, and playback sits at
        // least one buffer behind. lowLatencyMode only lets hls.js skip the extra
        // safety margin it would otherwise keep; it cannot make an ordinary
        // playlist low-latency. Measured on the phone: 4.14s of media on the
        // playlist, produced every 0.17s.
        lowLatencyMode: lowLatency,
        // Keep the buffer shallow. A deep buffer on a live stream is only lag, so
        // these are what actually move the playhead: the size it will grow to,
        // and how far behind live it is allowed to sit.
        maxBufferLength: lowLatency ? 2 : 6,
        backBufferLength: lowLatency ? 4 : 30,
        liveSyncDurationCount: lowLatency ? 2 : 3,
        // Without this hls.js refuses to start at all when the manifest reports
        // no EXT-X-ENDLIST and the first sync point is behind the live edge.
        liveDurationInfinity: true,
        enableWorker: true,
        // The playlist is served without a Vary header, so a stale one can be
        // reused; that alone is a second or more of dead time.
        manifestLoadingMaxRetry: 2,
        manifestLoadingRetryDelay: 200,
        levelLoadingMaxRetry: 4,
        fragLoadingMaxRetry: 6,
      });
      hlsRef.current = hls;
      // Exposed so the page can be measured from outside: `__hls.config` is the
      // only place the effective buffer settings are visible once hls.js has
      // merged them with its own defaults.
      window.__hls = hls;
      hls.on(Hls.Events.ERROR, (_e, d) => {
        // A live stream drops fragments and reloads its playlist constantly; those
        // are recoverable and hls.js retries them itself. Only a fatal error needs
        // action, and the documented recovery is to rebuild the MediaSource.
        if (!d.fatal) return;
        // MEDIA_SOURCE_REQUIRES_RESET, not MEDIA_SOURCE_RESET: the shorter name
        // does not exist on ErrorDetails, so the comparison was always false and
        // this branch never ran. The value the event carries is the
        // "mediaSourceRequiresReset" string either way.
        if (
          d.details === Hls.ErrorDetails.MEDIA_SOURCE_REQUIRES_RESET ||
          d.details === Hls.ErrorDetails.OTHER_MEDIA_ERROR
        ) {
          log('HLS: recreating MediaSource after ' + d.details);
          setHlsError(null);
          hls.recoverMediaError();
          return;
        }
        setHlsError(d.details || 'hls_error');
      });
      // The phone starts the H.264 encoder lazily, on the first playlist request.
      // The server now holds that request open until the first keyframe exists
      // (StreamServer.handleHlsPlaylist), so hls.js sees a 200 on its very first
      // manifest load instead of a 503 it would treat as fatal. An earlier
      // client-side retry loop waited for the same thing here and was removed:
      // it duplicated the server's wait and raced it.
      if (!hlsRef.current) setHlsError('hls_warming');

      // Checked after the wait as well, not only at the top of run(): this
      // polls for the playlist, and an unmount during that poll used to carry
      // on and attach a source to an instance the cleanup had already destroyed.
      if (cancelled) return;

      hls.loadSource('/hls.m3u8');
      hls.attachMedia(vid);

      // Firefox rejects our fMP4 init segment in MP4Demuxer::Init() on bytes
      // ffmpeg decodes without complaint, and nothing on the phone side can fix
      // that. Switch to the stream that is known to work everywhere rather than
      // leaving the user to discover the workaround.
      fallbackTimer = setTimeout(() => {
        if (hlsRef.current !== hls) return;
        if (vid.readyState > 2 || vid.currentTime > 0) return;
        log('HLS: no frames after 8s, falling back to MJPEG');
        hls.destroy();
        hlsRef.current = null;
        setHlsError('hls_unplayable_mjpeg');
      }, 8000);

      // Autoplay can be refused; a muted+playsinline video is allowed far more often.
      vid.muted = true;
      vid.play().catch(() => {});
    };

    run();

    return () => {
      cancelled = true;
      if (fallbackTimer) clearTimeout(fallbackTimer);
      if (hlsRef.current) {
        hlsRef.current.destroy();
        hlsRef.current = null;
      }
    };
  }, [mode, running, lowLatency, fellBack]);

  return html`
    <div class="stream" ref=${boxRef}>
      <img ref=${imgRef} alt="Live stream" style=${useMjpeg && running ? '' : 'display:none'} />
      <video
        ref=${vidRef}
        playsinline
        muted
        autoplay
        style=${mode === 'hls' && !fellBack ? '' : 'display:none'}
      ></video>
      ${mode === 'rtsp' &&
      running &&
      html`<div id="rtsp-panel" class="off">
        <div class="off-title">${t('modeRtsp')}</div>
        <div class="off-detail">${t('rtspHint')}</div>
        <code id="rtsp-url">${rtspUrl || ''}</code>
        <button
          id="bRtspCopy"
          class="small secondary"
          onClick=${async () => {
            if (!rtspUrl) return;
            try {
              await navigator.clipboard.writeText(rtspUrl);
              setRtspCopied(true);
              setTimeout(() => setRtspCopied(false), 1500);
            } catch {
              setRtspCopied(false);
            }
          }}
        >
          ${rtspCopied ? t('copied') : t('copy')}
        </button>
      </div>`}
      <${StreamControls}
        boxRef=${boxRef}
        codec=${audioCodec}
        enabled=${audioEnabled}
        running=${running}
      />
      ${!running &&
      html`<div class="off">
        <${Icon} path=${mdiCameraOff} class="off-mark" />
        <div class="off-title">${t('streamOffline')}</div>
        <div class="off-detail">${t('stopped')}</div>
      </div>`}
      ${fellBack && html`<div class="badge">HLS unsupported here, MJPEG</div>`}
      ${hlsError === 'hls_warming' && html`<div class="off">${t('hlsWarming')}</div>`}
      ${hlsError &&
      !fellBack &&
      hlsError !== 'hls_warming' &&
      running &&
      html`<div class="off">${hlsMessage(hlsError)}</div>`}
    </div>
  `;
}

// ── app ─────────────────────────────────────────────────────────────────────

// Small perf dock: requestAnimationFrame FPS and (Chrome) JS heap size. Cheap
// enough to leave on even on a Redmi Note-class phone.
function usePerformanceProfiler(setProf) {
  useEffect(() => {
    let frames = 0;
    let last = performance.now();
    let raf = 0;
    const tick = (now) => {
      frames++;
      if (now - last >= 1000) {
        setProf((p) => ({ ...p, fps: frames }));
        frames = 0;
        last = now;
      }
      raf = requestAnimationFrame(tick);
    };
    raf = requestAnimationFrame(tick);
    const iv = setInterval(() => {
      const m = performance.memory;
      if (m) setProf((p) => ({ ...p, heap: Math.round(m.usedJSHeapSize / 1048576) }));
    }, 1000);
    return () => {
      cancelAnimationFrame(raf);
      clearInterval(iv);
    };
  }, [setProf]);
}

function App() {
  const [status, setStatus] = useState(null);
  const [sensors, setSensors] = useState(null);
  const [online, setOnline] = useState(true);
  const [mode, setMode] = useState(() => localStorage.getItem('ocubea_mode') || 'mjpeg');
  const [lowLatency, setLowLatency] = useState(() => localStorage.getItem('ocubea_ll') === '1');
  const [clips, setClips] = useState([]);
  const [clipMeta, setClipMeta] = useState(null);
  const [showTimeline, setShowTimeline] = useState(false);
  // Clip telemetry is polled on its own, separately from the file lists: it
  // changes while a clip is being written and there is no reason to re-read the
  // whole list for that. `dropped` in particular is the only way to see frames
  // the encoder could not keep up with.
  const [clipRec, setClipRec] = useState(null);
  // which clip the <video> preview is showing, if any
  const [clipPreview, setClipPreview] = useState(null);
  const [prof, setProf] = useState({ fps: 0, heap: 0 });
  const [metrics, setMetrics] = useState(null);
  const [showControls, setShowControls] = useState(false);
  const [activeTab, setActiveTab] = useState('live');
  const goTab = (id) => {
    setActiveTab(id);
    if (id === 'timeline') {
      setShowTimeline(true);
      return;
    }
    setShowTimeline(false);
    if (id === 'controls') {
      setShowControls(true);
      setTimeout(
        () => document.querySelector('.controls-panel')?.scrollIntoView({ behavior: 'smooth' }),
        60,
      );
      return;
    }
    setShowControls(false);
    setTimeout(() => document.getElementById(id)?.scrollIntoView({ behavior: 'smooth' }), 60);
  };
  usePerformanceProfiler(setProf);
  // Pipeline span timings for the profiler graph, slowest first.
  const spans =
    metrics && metrics.spans
      ? Object.entries(metrics.spans)
          .sort((a, b) => b[1].p95_ms - a[1].p95_ms)
          .slice(0, 8)
      : [];
  const spansMax = spans.length ? spans[0][1].p95_ms || 1 : 1;
  const toggleProfiling = async () => {
    const on = !(metrics && metrics.enabled);
    try {
      await api('/metrics/enable?on=' + (on ? '1' : '0'), { method: 'POST' });
    } catch {
      /* optional */
    }
    try {
      setMetrics(await get('/metrics.json'));
    } catch {
      /* optional */
    }
  };
  const [flash, setFlash] = useState('');
  const [token, setTokenState] = useState(() => getToken());
  // i18n.js owns the choice; the header just reflects it and flips it.
  const [lang] = useState(T_LANG); // 'pl' | 'en'
  // Neither value is reported back by status.json, so these are the phone's
  // settings held in the UI. Kept in state (not constants) so the slider shows
  // where it was left after a reload, and sent on every input event.
  const [preRecord, setPreRecord] = useState(PRE_RECORD_DEFAULT);
  const [maxClip, setMaxClip] = useState(MAX_CLIP_DEFAULT);

  const poll = useCallback(async () => {
    try {
      const s = await get('/status.json');
      setStatus(s);
      setOnline(true);
    } catch {
      // The phone is restarting. Say so rather than leaving stale numbers up
      // that look live.
      setOnline(false);
      return;
    }
    try {
      setSensors(await get('/sensors.json'));
    } catch {
      /* optional */
    }
    // Metrics for the profiler section. Ignore failures; a phone without the
    // profiler enabled reports the same thing every poll anyway.
    try {
      setMetrics(await get('/metrics.json'));
    } catch {
      /* optional */
    }
    // Same 1s cadence as the rest. Failures are ignored: a phone with the clip
    // writer disabled may not answer, and that must not take the status poll
    // down with it.
    try {
      setClipRec(await clipRecordingState());
    } catch {
      /* optional */
    }
  }, []);

  useEffect(() => {
    poll();
    const h = setInterval(poll, 1000);
    return () => clearInterval(h);
  }, [poll]);

  const loadLists = useCallback(async () => {
    // These answer with { clips: [...] } and { recordings: [...] }, not bare
    // arrays; reading the response itself rendered an empty list with no error.
    try {
      const r = await get('/clips');
      setClips(r.clips || []);
      setClipMeta(r);
    } catch {
      /* not mounted */
    }
  }, []);

  useEffect(() => {
    loadLists();
    const h = setInterval(loadLists, 5000);
    return () => clearInterval(h);
  }, [loadLists]);

  // Every action goes through here so a failure is visible instead of silent.
  // fn is a callable (a helper from state.js) rather than a bare path, because
  // the phone takes some parameters in the query string and some in a body, and
  // a wrong guess there is answered with 200 "ok" and no effect at all.
  const act = useCallback(async (fn, ...args) => {
    const after = typeof args[args.length - 1] === 'function' ? args.pop() : null;
    try {
      await fn(...args);
      if (after) await after();
    } catch (e) {
      setFlash(String(e.message || e));
      setTimeout(() => setFlash(''), 4000);
    }
  }, []);

  const setModeBoth = (m) => {
    setMode(m);
    localStorage.setItem('ocubea_mode', m);
  };
  const running = !!(status && status.camera_active);

  const s = status || {};
  const sensorsDev = sensors && sensors.device ? sensors.device : {};
  // status.json is flat: torch, zoom and front_camera are top-level keys, not
  // members of a "device" object that does not exist. Reading them off a missing
  // object rendered every optics control permanently off.
  const audio = s.audio || {};
  // zoom is { level, max } with max around 3.0, and the server maps anything
  // <= 1 as a step, so it must be sent as an absolute level in that range.
  // Handing it 0-100 made the camera jump to its 3x limit and then stay there.
  const zoom = s.zoom || {};
  const zoomLevel = zoom.level || 1;
  const zoomMax = zoom.max || 3;
  const recording = s.recording || {};
  // status.json nests these under "motion": { enabled, detected, sensitivity }.
  const motion = (s.behaviors && s.behaviors.motion) || s.motion || {};

  if (showTimeline) {
    const now = Date.now();
    const windowMs = 24 * 3600 * 1000;
    const start = now - windowMs;
    const sorted = [...clips].sort((a, b) => (a.modified || 0) - (b.modified || 0));
    const totalBytes =
      clipMeta && clipMeta.bytes != null
        ? clipMeta.bytes
        : clips.reduce((n, c) => n + (c.size || 0), 0);
    return html` <div class="timeline-page">
      <div class="topbar timeline-topbar">
        <${TopTabs} activeTab=${activeTab} goTab=${goTab} t=${t} />
      </div>
      <div class="tl-head">
        <button class="ctl" onClick=${() => goTab('live')}>${t('back')}</button>
        <h1>${t('timeline')}</h1>
      </div>
      <div class="tl-stats">
        <span>${t('clips')}: ${clips.length}</span>
        <span>${t('totalSize')}: ${bytes(totalBytes)}</span>
        ${clipMeta &&
        clipMeta.free != null &&
        html`<span>${t('free')}: ${bytes(clipMeta.free)}</span>`}
      </div>
      <div class="tl-strip" role="img" aria-label=${t('timeline')}>
        ${sorted.map((c) => {
          const at = c.start || c.modified || start;
          const pct = Math.max(0, Math.min(100, ((at - start) / windowMs) * 100));
          return html`<button
            class=${'tl-mark' + (c.recording ? ' active' : '')}
            style=${`left:${pct}%`}
            title=${c.name + (c.duration ? ' · ' + Math.round(c.duration / 1000) + 's' : '')}
            onClick=${() => {
              setClipPreview(c.name);
              setTimeout(
                () => document.querySelector('.preview')?.scrollIntoView({ behavior: 'smooth' }),
                60,
              );
            }}
          ></button>`;
        })}
        ${Array.from(
          { length: 24 },
          (_, h) =>
            html`<span class="tl-tick" style=${`left:${(h / 24) * 100}%`}
              >${new Date(start + h * 3600 * 1000).toLocaleTimeString([], {
                hour: 'numeric',
              })}</span
            >`,
        )}
      </div>
      <div class="tl-hours"><span>${t('last24')}</span></div>
      <section class="files">
        ${clips.length === 0
          ? html`<p class="dim">${t('noClips')}</p>`
          : clips.map(
              (c) =>
                html` <div class="row file">
                  <span
                    class="name"
                    title=${c.name}
                    onClick=${() => {
                      setClipPreview(c.name);
                      setTimeout(
                        () =>
                          document
                            .querySelector('.preview')
                            ?.scrollIntoView({ behavior: 'smooth' }),
                        60,
                      );
                    }}
                    >${c.name}</span
                  >
                  <span class="size">${bytes(c.size)}</span>
                  ${c.start &&
                  html`<span class="size">${new Date(c.start).toLocaleString()}</span>`}
                  ${c.duration
                    ? html`<span class="size"
                        >${t('duration')} ${Math.round(c.duration / 1000)}s</span
                      >`
                    : ''}
                  <a
                    class="ctl"
                    href=${'/clips/' + encodeURIComponent(c.name)}
                    download
                    title=${t('download')}
                    ><${Icon} path=${mdiDownload} /><span class="sr">${t('download')}</span></a
                  >
                  >
                  <button
                    class="ctl"
                    onClick=${() => act(clipOnFile, 'delete', c.name, loadLists)}
                    title=${t('deleteClip')}
                  >
                    <${Icon} path=${mdiDelete} /><span class="sr">${t('deleteClip')}</span>
                  </button>
                </div>`,
            )}
      </section>
      ${clipPreview &&
      html` <section class="preview">
        <h2>${t('clipPreview')}</h2>
        <video
          src=${'/clips/' + encodeURIComponent(clipPreview)}
          controls
          autoplay
          playsinline
          style="width:100%;max-height:60vh;background:#000"
        ></video>
        <div class="row">
          <a class="ctl" href=${'/clips/' + encodeURIComponent(clipPreview)} download
            >${t('download')}</a
          >
          <button class="ctl danger" onClick=${() => setClipPreview(null)}>${t('close')}</button>
        </div>
      </section>`}
    </div>`;
  }

  return html`
    <div class="shell">
      <aside class="side" aria-label="Camera navigation">
        <div class="side-head">
          <${Icon} path=${mdiCamera} class="brand-icon" />
          <h1>OcuBea</h1>
          <span class="dot" aria-hidden="true"></span>
        </div>
        <div class="side-camera">
          <${Icon} path=${mdiCamera} />
          <div>
            <strong>Camera 1</strong>
            <span>${running ? t('live') : t('stopped')}</span>
          </div>
        </div>
        <dl class="side-status">
          <dt>${t('fps')}</dt>
          <dd>${s.fps || 0}</dd>
          <dt>${t('resolution')}</dt>
          <dd>${s.resolution || t('off')}</dd>
          <dt>${t('uptime')}</dt>
          <dd>${uptime(s.uptime_s || 0)}</dd>
        </dl>
      </aside>
      <div class="work">
        <div class="topbar">
          <header>
            <div class="camera-title">
              <span class="camera-name">Camera 1</span>
              <span class="camera-sub">${sensorsDev.model || 'Sony F3311'}</span>
            </div>
            <span class=${'pill ' + (running && online ? 'on' : 'off')}>
              <${Icon} path=${!online ? mdiCameraOff : running ? mdiCheck : mdiStop} />
              ${!online
                ? t('phoneOffline')
                : running
                  ? t('live') + ' · ' + (s.fps || 0) + ' ' + t('fps')
                  : t('stopped')}
            </span>

            <button
              class="lang"
              title=${t('language')}
              onClick=${() => {
                // lang, not T: T is the resolved translation table, so comparing it
                // to 'pl' was always false and the button always offered EN.
                localStorage.setItem('ocubea_lang', lang === 'pl' ? 'en' : 'pl');
                location.reload();
              }}
            >
              <${Icon} path=${mdiTranslate} /><span>${lang.toUpperCase()}</span>
            </button>
          </header>
          <${TopTabs} activeTab=${activeTab} goTab=${goTab} t=${t} />
        </div>

        <main>
          ${
            /* Picture and audio in one box: the speaker control belongs next to the
          stream it controls, not three sections further down under the
          security panel.*/ null
          }
          <div class=${'stage' + (running ? '' : ' offline')} id="live">
            <${Stream}
              mode=${mode}
              running=${running}
              lowLatency=${lowLatency}
              audioCodec=${audio.codec}
              audioEnabled=${!!audio.enabled}
              rtspUrl=${(s.rtsp || {}).url || ''}
            />
            <${LiveAudio} codec=${audio.codec} enabled=${!!audio.enabled} running=${running} />
          </div>

          ${flash && html`<div class="flash">${flash}</div>`}
          ${showControls &&
          html`<section class="controls-panel">
            <h2>${t('controls')}</h2>
            <div class="control-group">
              <span class="group-label">${t('live')}</span>
              <div class="row">
                <button
                  id="bStream"
                  class="big danger primary-weight"
                  disabled=${!running}
                  onClick=${() => act(setSetting, 'force_stop', '1')}
                >
                  <${Icon} path=${mdiStop} /><span>${t('stop')}</span>
                </button>
                <button
                  id="bStart"
                  class="big primary primary-weight"
                  onClick=${() => act(setSetting, 'force_start', '1')}
                >
                  <${Icon} path=${mdiPlay} /><span>${t('start')}</span>
                </button>
                <button
                  class="big secondary"
                  id="bMode"
                  onClick=${() => {
                    const modes = ['mjpeg', 'hls', 'rtsp'];
                    const next = modes[(modes.indexOf(mode) + 1) % modes.length];
                    setModeBoth(next);
                  }}
                >
                  <${Icon} path=${mdiVideo} /><span
                    >${t('mode')}:
                    ${t(
                      mode === 'mjpeg' ? 'modeMjpeg' : mode === 'hls' ? 'modeHls' : 'modeRtsp',
                    )}</span
                  >
                </button>
                <button
                  id="bLL"
                  class=${'big secondary' + (lowLatency ? ' on' : '')}
                  onClick=${() => {
                    const v = !lowLatency;
                    setLowLatency(v);
                    localStorage.setItem('ocubea_ll', v ? '1' : '0');
                    // The client flag is half the job. The player cannot start a
                    // segment before the muxer closes it, so the profile on the phone
                    // is what sets the floor: LOW_LATENCY cuts segments to 120ms and
                    // sync to 1, DEFAULT is 250ms/3. Measured on the phone, DEFAULT
                    // put 4.14s of media on the playlist -- with `lowLatencyMode`
                    // alone the button changed nothing an end viewer could see.
                    act(setHlsProfile, v ? 'low' : 'default', poll);
                  }}
                >
                  <${Icon} path=${mdiFlash} /><span
                    >${t('lowLatency')}: ${lowLatency ? t('on') : t('off')}</span
                  >
                </button>
                <${HlsQuality} />
                <button
                  id="bShot"
                  class="big secondary"
                  onClick=${() => {
                    const a = document.createElement('a');
                    a.href = '/shot.jpg?t=' + Date.now();
                    a.download = 'ocubea-' + Date.now() + '.jpg';
                    a.click();
                  }}
                >
                  <${Icon} path=${mdiImage} /><span>${t('snapshot')}</span>
                </button>
              </div>
            </div>
          </section>`}

          <section class="split" id="optics">
            <h2 class="span2">${t('optics')}</h2>
            <div class="col-ctl">
              <${Row} label=${t('zoom')}>
                <${Slider}
                  value=${Math.round((zoomLevel - 1) * 100)}
                  max=${Math.round((zoomMax - 1) * 100)}
                  step=${1}
                  id="zoom"
                  label=${t('zoom')}
                  onInput=${(v) => {
                    // The phone reads any value <= 1 as a *step* rather than a level
                    // (setZoom(1f + zoom)), so 1.00 itself lands on 2.0x. A hair above
                    // 1 is the smallest absolute level it will honour, which is what
                    // the bottom of the slider means to a user.
                    const level = 1 + (zoomMax - 1) * (v / (Math.round((zoomMax - 1) * 100) || 1));
                    act(ptz, { zoom: Math.max(1.01, level).toFixed(2) });
                  }}
                />
                <input
                  id="zoom-value"
                  class="val num"
                  type="number"
                  inputmode="decimal"
                  min="1.0"
                  max=${zoomMax.toFixed(1)}
                  step="0.1"
                  value=${zoomLevel.toFixed(1)}
                  aria-label=${t('zoom')}
                  onChange=${(e) => {
                    // A typed value has to go through the same mapping as the drag,
                    // or the field would report one number while the camera held
                    // another. The same 1.01 floor applies: 1.00 is a step, not a
                    // level, to the phone.
                    const typed = +e.target.value;
                    if (!Number.isFinite(typed) || typed <= 1) return;
                    const level = 1 + (zoomMax - 1) * ((typed - 1) / (zoomMax - 1 || 1));
                    act(ptz, { zoom: Math.max(1.01, level).toFixed(2) });
                  }}
                />
              <//>
              <${JpegQuality}
                value=${s.jpeg_quality != null ? s.jpeg_quality : 82}
                onInput=${(v) => act(setSetting, 'jpeg_quality', v, poll)}
              />
              <${Row} label=${t('effect')}>
                <select
                  id="effect"
                  class="ctl"
                  value=${s.effect || 'none'}
                  aria-label=${t('effect')}
                  onChange=${(e) => act(setSetting, 'effect', e.target.value, poll)}
                >
                  ${EFFECTS.map(
                    ([id, key]) =>
                      html`<option value=${id} selected=${(s.effect || 'none') === id}>
                        ${t(key)}
                      </option>`,
                  )}
                </select>
              <//>
            </div>
            <div class="col-tiles">
              <${Tile}
                id="bTorch"
                on=${!!s.torch}
                label=${t('torch')}
                onChange=${(v) => act(setSetting, 'torch', v ? 'on' : 'off', poll)}
                icon=${mdiLightbulb}
              />
              <${Tile}
                id="bFocus"
                on=${false}
                label=${t('autofocus')}
                onChange=${() => act(focus, 0.5, 0.5)}
                momentary=${true}
                icon=${mdiFocusAuto}
              />
              <${Tile}
                id="bFocusLock"
                on=${!!s.focus_locked}
                label=${t('focusLock')}
                onChange=${(v) => act(setSetting, 'focus_lock', v ? 'on' : 'off', poll)}
                icon=${mdiCameraIris}
              />
              ${
                /* ffc is the one endpoint that genuinely implements "toggle": it
                    reads the camera state and inverts it (StreamServer.kt:890).
                    "front"/"back" are NOT accepted -- the arm checks value == "on",
                    so set=front answers "ok" and changes nothing, which is a second
                    way of getting a dead-looking control. Verified on the phone.*/ null
              }
              <${Tile}
                id="bFlip"
                on=${!!s.front_camera}
                label=${t('flip')}
                onChange=${() => act(setSetting, 'ffc', 'toggle', poll)}
                icon=${mdiCameraSwitch}
              />
            </div>
            <div class="col-ctl">
              <${Row} label=${t('quality')}>
                <select
                  id="quality"
                  class="ctl"
                  value=${qualityKey(s.resolution)}
                  aria-label=${t('quality')}
                  onChange=${(e) => act(setSetting, 'quality', e.target.value, poll)}
                >
                  ${QUALITIES.map(
                    ([id, label]) =>
                      html`<option value=${id} selected=${qualityKey(s.resolution) === id}>
                        ${label}
                      </option>`,
                  )}
                </select>
              <//>
              <${Orientation}
                value=${s.orientation || 'landscape'}
                options=${(s.avail && s.avail.orientation) || ORIENTATIONS}
                onChange=${(v) => act(setSetting, 'orientation', v, poll)}
              />
            </div>
          </section>

          <section id="security">
            <h2>${t('security')}</h2>
            <div class="tiles cols-2">
              ${
                /* onChange receives the NEXT state, not the current one. These two
              call sites used to discard it and send the literal string
              "toggle", which the phone reads as a fixed value: for
              night_vision ("value != off") that is always ON, for
              motion_detection ("value == on") always OFF. So night vision
              could not be turned off and motion could not be turned back on
              -- the button looked fine and did the opposite of what its label
              said. Sending the real state works for every setting and needs no
              server-side toggle.*/ null
              }
              <${Tile}
                id="bNight"
                on=${!!s.night_vision}
                label=${t('nightVision')}
                onChange=${(v) => act(setSetting, 'night_vision', v ? 'on' : 'off', poll)}
                icon=${mdiWeatherNight}
              />
              <${Tile}
                id="bMotion"
                on=${!!motion.enabled}
                label=${t('motion')}
                onChange=${(v) => act(setSetting, 'motion_detection', v ? 'on' : 'off', poll)}
                icon=${mdiPulse}
              />
            </div>
            <${Row} label=${t('sensitivity')}>
              <${Slider}
                value=${motion.sensitivity != null ? motion.sensitivity : 1}
                min=${1}
                max=${10}
                step=${1}
                id="sens"
                label=${t('sensitivity')}
                onInput=${(v) => act(setSetting, 'motion_sensitivity', v, poll)}
              />
              <span class="val">${motion.sensitivity != null ? motion.sensitivity : t('off')}</span>
            <//>
            <${Row} label=${t('motionPreview')}>
              <${Tile}
                id="bMotionPreview"
                on=${!!motion.preview}
                label=${t('motionPreview')}
                onChange=${(v) => act(setSetting, 'motion_preview', v ? 'on' : 'off', poll)}
                icon=${mdiEye}
              />
              <span class="val">${motion.sensor != null ? motion.sensor : 0}</span>
            <//>
            <${Row} label=${t('zones')}>
              <div class="zone-grid">
                ${Array.from({ length: 12 }, (_, i) => {
                  const on = (motion.zones || '111111111111')[i] !== '0';
                  return html`<button
                    class=${'zone-cell' + (on ? ' on' : '')}
                    onClick=${() => {
                      const mask = (motion.zones || '111111111111').split('');
                      mask[i] = mask[i] === '1' ? '0' : '1';
                      act(setSetting, 'motion_zones', mask.join(''), poll);
                    }}
                    aria-label=${t('zones') + ' ' + (i + 1)}
                  ></button>`;
                })}
              </div>
            <//>
            <${Row} label=${t('preRecord')}>
              <${Slider}
                value=${preRecord}
                min=${0}
                max=${10}
                step=${1}
                id="pre"
                label=${t('preRecord')}
                onInput=${(v) => {
                  setPreRecord(v);
                  act(setSetting, 'pre_record_seconds', v, poll);
                }}
              />
              <span class="val">${preRecord}${t('sec')}</span>
            <//>
            <${Row} label=${t('maxClip')}>
              <${Slider}
                value=${maxClip}
                min=${10}
                max=${600}
                step=${10}
                id="clip"
                label=${t('maxClip')}
                onInput=${(v) => {
                  setMaxClip(v);
                  act(setSetting, 'max_clip_seconds', v, poll);
                }}
              />
              <span class="val">${maxClip}${t('sec')}</span>
            <//>
          </section>

          <section id="audio">
            <h2>${t('audio')}</h2>
            <div class="tiles cols-1">
              <${Tile}
                id="bAudOn"
                on=${!!audio.enabled}
                label=${t('audioEnabled')}
                onChange=${(v) => act(setSetting, 'audio_enabled', v ? 'on' : 'off', poll)}
                icon=${mdiVolumeHigh}
              />
            </div>
            ${AudioCodecs(audio.available).map(
              ([id, key]) =>
                html` <${Row} label=${t(key)}>
                  <input
                    id=${'ac_' + id}
                    type="radio"
                    name="acodec"
                    value=${id}
                    aria-label=${t(key)}
                    checked=${(audio.codec || 'none') === id}
                    onChange=${() => act(setAudioCodec, id, poll)}
                  />
                  <span class="dim">${t('audioNote_' + id)}</span>
                <//>`,
            )}
            <p class="dim">${t('audioNote')}</p>
            <dl>
              <dt>${t('audioCodec')}</dt>
              <dd>${audio.enabled ? audio.codec : t('off')}</dd>
              <dt>${t('available')}</dt>
              <dd>${audio.available || t('off')}</dd>
            </dl>
          </section>
          <section class="ret">
            <h2>${t('retention')}</h2>
            <${Row} label=${t('maxSpaceMb')}>
              <${Slider}
                id="ret-space"
                min=${64}
                max=${65536}
                step=${1}
                value=${s.clip_max_space_mb ?? 4096}
                label=${t('maxSpaceMb')}
                onInput=${(v) => act(setSetting, 'clip_max_space_mb', v, poll)}
              />
              <input
                id="ret-space-value"
                class="val num"
                type="number"
                min="64"
                max="65536"
                step="1"
                value=${s.clip_max_space_mb ?? 4096}
                aria-label=${t('maxSpaceMb')}
                onChange=${(e) => {
                  const typed = Math.max(64, Math.min(65536, Math.round(+e.target.value || 0)));
                  if (typed === s.clip_max_space_mb) return;
                  act(setSetting, 'clip_max_space_mb', typed, poll);
                }}
              />
            <//>
            <${Row} label=${t('maxAgeHours')}>
              <${Slider}
                id="ret-age"
                min=${1}
                max=${2160}
                step=${1}
                value=${s.clip_max_age_hours ?? 168}
                label=${t('maxAgeHours')}
                onInput=${(v) => act(setSetting, 'clip_max_age_hours', v, poll)}
              />
              <input
                id="ret-age-value"
                class="val num"
                type="number"
                min="1"
                max="2160"
                step="1"
                value=${s.clip_max_age_hours ?? 168}
                aria-label=${t('maxAgeHours')}
                onChange=${(e) => {
                  const typed = Math.max(1, Math.min(2160, Math.round(+e.target.value || 0)));
                  if (typed === s.clip_max_age_hours) return;
                  act(setSetting, 'clip_max_age_hours', typed, poll);
                }}
              />
            <//>
            <${Row} label=${t('maxFiles')}>
              <${Slider}
                id="ret-files"
                min=${10}
                max=${5000}
                step=${1}
                value=${s.clip_max_files ?? 500}
                label=${t('maxFiles')}
                onInput=${(v) => act(setSetting, 'clip_max_files', v, poll)}
              />
              <input
                id="ret-files-value"
                class="val num"
                type="number"
                min="10"
                max="5000"
                step="1"
                value=${s.clip_max_files ?? 500}
                aria-label=${t('maxFiles')}
                onChange=${(e) => {
                  const typed = Math.max(10, Math.min(5000, Math.round(+e.target.value || 0)));
                  if (typed === s.clip_max_files) return;
                  act(setSetting, 'clip_max_files', typed, poll);
                }}
              />
            <//>
          </section>

          <section class="files" id="clips">
            <h2>${t('clips')} ${clips.length}</h2>
            <!-- Telemetry the old UI showed and this one had dropped entirely.
             "Record 30s" used to give no feedback at all while it wrote, and a
             failing write reported nothing -- the error field is the phone's
             own clipState error, and dropped frames are the one number that
             says the encoder was falling behind. -->
            ${clipRec &&
            html` <dl class="kv">
              <dt>${t('recState')}</dt>
              <dd>${clipRec.active ? t('recording') : clipRec.armed ? t('armed') : t('idle')}</dd>
              ${clipRec.file &&
              html`<dt>${t('recFile')}</dt>
                <dd>${clipRec.file}</dd>`}
              <dt>${t('recFrames')}</dt>
              <dd>${clipRec.frames}</dd>
              ${clipRec.dropped > 0 &&
              html`<dt>${t('recDropped')}</dt>
                <dd class="warn">${clipRec.dropped}</dd>`}
              ${clipRec.bytes > 0 &&
              html`<dt>${t('recBytes')}</dt>
                <dd>${bytes(clipRec.bytes)}</dd>`}
              ${clipRec.error &&
              html`<dt>${t('recError')}</dt>
                <dd class="warn">${clipRec.error}</dd>`}
            </dl>`}
            <div class="row">
              <button
                id="bRecNow"
                class="ctl primary"
                onClick=${() => act(recordNow, 30, loadLists)}
              >
                <${Icon} path=${mdiRecordCircle} /><span>${t('recordNow')}</span>
              </button>
              <button id="bRecStop" class="ctl" onClick=${() => act(stopClipRecording, loadLists)}>
                <${Icon} path=${mdiStop} /><span>${t('stopClip')}</span>
              </button>
              <button id="bRefreshClips" class="ctl" onClick=${() => act(loadLists)}>
                <${Icon} path=${mdiRefresh} /><span>${t('refresh')}</span>
              </button>
              <button
                id="bPruneClips"
                class="ctl"
                disabled=${clips.length === 0}
                onClick=${() => act(pruneClips, loadLists)}
              >
                <${Icon} path=${mdiTune} /><span>${t('applyLimits')}</span>
              </button>
              <button
                id="bClearClips"
                class="ctl danger"
                disabled=${clips.length === 0}
                onClick=${() => act(clearClips, loadLists)}
              >
                <${Icon} path=${mdiDelete} /><span>${t('deleteAll')}</span>
              </button>
            </div>
            ${clips.length === 0
              ? html`<p class="dim">${t('noClips')}</p>`
              : clips.map(
                  (c) =>
                    html` <div class="row file">
                      <span
                        class="name"
                        title=${c.name}
                        onClick=${() => {
                          setClipPreview(c.name);
                          setTimeout(
                            () =>
                              document
                                .querySelector('.preview')
                                ?.scrollIntoView({ behavior: 'smooth' }),
                            60,
                          );
                        }}
                        >${c.name}</span
                      >
                      <span class="size">${bytes(c.size)}</span>
                      <a
                        class="ctl"
                        href=${'/clips/' + encodeURIComponent(c.name)}
                        download
                        title=${t('download')}
                        ><${Icon} path=${mdiDownload} /><span class="sr">${t('download')}</span></a
                      >
                      >
                      <button
                        id="clipDelete"
                        class="ctl"
                        onClick=${() => act(clipOnFile, 'delete', c.name, loadLists)}
                        title=${t('deleteClip')}
                      >
                        <${Icon} path=${mdiDelete} /><span class="sr">${t('deleteClip')}</span>
                      </button>
                    </div>`,
                )}
          </section>

          <section id="device">
            <h2>${t('device')}</h2>
            <dl>
              <dt>Model</dt>
              <dd>${sensorsDev.model || t('noData')}</dd>
              <dt>${t('battery')}</dt>
              <dd>
                ${sensors && sensors.battery
                  ? sensors.battery.level +
                    '% · ' +
                    (sensors.battery.status ? t('battery_' + sensors.battery.status) : t('noData'))
                  : t('noData')}
              </dd>
              <dt>${t('storage')}</dt>
              <dd>
                ${sensors && sensors.storage
                  ? bytes(sensors.storage.free_mb * 1048576)
                  : t('noData')}
              </dd>
            </dl>
          </section>

          ${clipPreview &&
          html` <section class="preview">
            <h2>${t('clipPreview')}</h2>
            <video
              src=${'/clips/' + encodeURIComponent(clipPreview)}
              controls
              autoplay
              playsinline
              style="width:100%;max-height:60vh;background:#000"
            ></video>
            <div class="row">
              <a class="ctl" href=${'/clips/' + encodeURIComponent(clipPreview)} download
                >${t('download')}</a
              >
              <button id="clipCloseBtn" class="ctl danger" onClick=${() => setClipPreview(null)}>
                ${t('close')}
              </button>
            </div>
          </section>`}

          <section id="api">
            <h2>${t('api')}</h2>
            <${Row} label=${t('token')}>
              <input
                class="text"
                type="password"
                value=${token}
                placeholder="…"
                onInput=${(e) => setTokenState(e.target.value)}
                onChange=${(e) => {
                  setToken(e.target.value);
                  setTokenState(e.target.value);
                }}
              />
            <//>
            <p class="dim">${t('tokenHint')}</p>
          </section>
          <details class="prof" id="prof">
            <summary>${t('performance')}</summary>
            <div class="prof-head">
              <button class="btn" onClick=${toggleProfiling}>
                ${metrics && metrics.enabled ? t('stopProfiling') : t('startProfiling')}
              </button>
              <span class="dim">${t('profilingNote')}</span>
            </div>
            <dl>
              <dt>FPS</dt>
              <dd>${prof.fps}</dd>
              <dt>${t('JS heap (MB)') || 'JS heap (MB)'}</dt>
              <dd>${prof.heap}</dd>
            </dl>
            ${!(metrics && metrics.enabled)
              ? html`<p class="dim">${t('profilingOff')}</p>`
              : html`<div>
                  ${metrics && metrics.rejected > 0
                    ? html`<p class="dim">
                        ${t('profilingRejected')}: ${metrics.rejected}/${metrics.max_spans || 64}
                      </p>`
                    : null}
                  ${spans.length
                    ? html`<div class="bars">
                        ${spans.map(
                          ([name, s]) =>
                            html`<div
                              class="bar"
                              title=${`p50 ${s.p50_ms.toFixed(2)} · p95 ${s.p95_ms.toFixed(2)} · p99 ${s.p99_ms.toFixed(2)} · max ${s.max_ms.toFixed(2)} · mean ${s.mean_ms.toFixed(2)} ms`}
                            >
                              <span class="bar-name">${name}</span>
                              <span class="bar-track"
                                ><i
                                  style=${{ width: Math.max(2, (s.p95_ms / spansMax) * 100) + '%' }}
                                ></i
                              ></span>
                              <span class="bar-val num">${s.p95_ms.toFixed(2)} ms · ${s.n}</span>
                            </div>`,
                        )}
                      </div>`
                    : html`<p class="dim">${t('profilingNoSpans')}</p>`}
                </div>`}
          </details>
        </main>
      </div>
    </div>
  `;
}

render(html`<${App} />`, document.getElementById('root'));
