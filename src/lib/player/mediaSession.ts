/**
 * Media Session wiring: lock-screen art, titles, transport buttons, and the
 * scrubber position. This is what makes headphone and Bluetooth buttons work
 * and what keeps the notification alive while the screen is off.
 *
 * Every call is feature-detected - Media Session is absent or partial on a lot
 * of browsers, and a missing action handler must never break playback.
 */

export interface MediaHandlers {
  play: () => void;
  pause: () => void;
  stop: () => void;
  seekBackward: () => void;
  seekForward: () => void;
  previousTrack: () => void;
  nextTrack: () => void;
  seekTo?: (time: number) => void;
}

function supported(): boolean {
  return typeof navigator !== 'undefined' && 'mediaSession' in navigator;
}

/**
 * Generate cover art at runtime.
 *
 * Android's media notification wants a real bitmap; an SVG will not render
 * there. Drawing a small canvas keeps the artwork on-brand without shipping
 * extra image assets.
 */
function makeArtwork(title: string): string | null {
  if (typeof document === 'undefined') return null;
  try {
    const size = 512;
    const canvas = document.createElement('canvas');
    canvas.width = size;
    canvas.height = size;
    const ctx = canvas.getContext('2d');
    if (!ctx) return null;

    const gradient = ctx.createLinearGradient(0, 0, size, size);
    gradient.addColorStop(0, '#6d5cff');
    gradient.addColorStop(1, '#1b1f2e');
    ctx.fillStyle = gradient;
    ctx.fillRect(0, 0, size, size);

    const initial = (title.trim()[0] ?? 'N').toUpperCase();
    ctx.fillStyle = 'rgba(255,255,255,0.92)';
    ctx.font = '600 260px system-ui, -apple-system, Segoe UI, Roboto, sans-serif';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText(initial, size / 2, size / 2 + 12);

    return canvas.toDataURL('image/png');
  } catch {
    return null;
  }
}

const artworkCache = new Map<string, string>();

/**
 * Inside the Narrato Android app, window.Native is the app's bridge. The app owns the lock
 * screen and keeps reading with the screen off, so it is told what is playing, and it calls
 * window.narratoMedia(action) when a lock-screen or notification button is pressed.
 */
interface NativeBridge {
  webMeta?: (title: string, chapter: string) => void;
  webState?: (state: string) => void;
}
function nativeBridge(): NativeBridge | null {
  return typeof window !== 'undefined' ? ((window as unknown as { Native?: NativeBridge }).Native ?? null) : null;
}
let currentHandlers: MediaHandlers | null = null;
if (typeof window !== 'undefined') {
  (window as unknown as { narratoMedia?: (a: string) => void }).narratoMedia = (a: string) => {
    const h = currentHandlers;
    if (!h) return;
    if (a === 'play') h.play();
    else if (a === 'pause') h.pause();
    else if (a === 'toggle') { if (lastState === 'playing') h.pause(); else h.play(); }
    else if (a === 'seekbackward') h.seekBackward();
    else if (a === 'seekforward') h.seekForward();
    else if (a === 'previoustrack') h.previousTrack();
    else if (a === 'nexttrack') h.nextTrack();
    else if (a === 'stop') h.stop();
  };
}
let lastState = 'none';

export function setMediaMetadata(opts: {
  title: string;
  chapter: string;
  author: string | null;
}): void {
  try { nativeBridge()?.webMeta?.(opts.title, opts.chapter || ''); } catch { /* bridge is optional */ }
  if (!supported()) return;

  let art = artworkCache.get(opts.title);
  if (art === undefined) {
    art = makeArtwork(opts.title) ?? '';
    artworkCache.set(opts.title, art);
  }

  try {
    navigator.mediaSession.metadata = new MediaMetadata({
      title: opts.chapter || opts.title,
      artist: opts.author ?? 'Narrato',
      album: opts.title,
      artwork: art ? [{ src: art, sizes: '512x512', type: 'image/png' }] : [],
    });
  } catch {
    /* Metadata is cosmetic; never let it break playback. */
  }
}

export function setMediaHandlers(handlers: MediaHandlers): void {
  currentHandlers = handlers;
  if (!supported()) return;

  const set = (action: MediaSessionAction, fn: MediaSessionActionHandler | null) => {
    try {
      navigator.mediaSession.setActionHandler(action, fn);
    } catch {
      /* Unsupported action on this browser. */
    }
  };

  set('play', () => handlers.play());
  set('pause', () => handlers.pause());
  set('stop', () => handlers.stop());
  set('seekbackward', () => handlers.seekBackward());
  set('seekforward', () => handlers.seekForward());
  set('previoustrack', () => handlers.previousTrack());
  set('nexttrack', () => handlers.nextTrack());
  set('seekto', (details) => {
    if (handlers.seekTo && typeof details.seekTime === 'number') handlers.seekTo(details.seekTime);
  });
}

export function clearMediaHandlers(): void {
  if (!supported()) return;
  const actions: MediaSessionAction[] = [
    'play', 'pause', 'stop', 'seekbackward', 'seekforward',
    'previoustrack', 'nexttrack', 'seekto',
  ];
  for (const a of actions) {
    try {
      navigator.mediaSession.setActionHandler(a, null);
    } catch {
      /* ignore */
    }
  }
}

export function setPlaybackState(state: 'playing' | 'paused' | 'none'): void {
  lastState = state;
  try { nativeBridge()?.webState?.(state); } catch { /* bridge is optional */ }
  if (!supported()) return;
  try {
    navigator.mediaSession.playbackState = state;
  } catch {
    /* ignore */
  }
}

/**
 * Feed the lock-screen scrubber.
 *
 * Chrome throws if duration is not finite or position exceeds it, which is easy
 * to hit mid-chunk-swap, so everything is clamped before it is handed over.
 */
export function setPositionState(duration: number, position: number, rate: number): void {
  if (!supported() || !('setPositionState' in navigator.mediaSession)) return;
  if (!Number.isFinite(duration) || duration <= 0) return;
  try {
    navigator.mediaSession.setPositionState({
      duration,
      position: Math.max(0, Math.min(position, duration)),
      playbackRate: rate > 0 ? rate : 1,
    });
  } catch {
    /* ignore */
  }
}
