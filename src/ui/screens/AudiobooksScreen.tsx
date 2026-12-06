import { useEffect } from 'react';

/**
 * Finished audiobooks (MP3/M4B files, or books made by Narrato Brain) with a native player:
 * keeps playing with the screen off, remembers the spot in each book, and highlights the
 * text while it reads when the book has a readalong.json.
 *
 * The player itself is audiobooks/index.html, shown in a frame; it talks to the Android app
 * through window.Native. In a plain browser there is no native player, so it says so.
 */
export function AudiobooksScreen({ active }: { active: boolean }): React.JSX.Element {
  const inApp = typeof (window as unknown as { Native?: unknown }).Native !== 'undefined';

  useEffect(() => {
    // The app reports finished imports to the top page; pass them to the player frame.
    const w = window as unknown as { onImport?: (msg: string, id?: string) => void };
    w.onImport = (msg: string, id?: string) => {
      const f = document.getElementById('audiobooks-frame') as HTMLIFrameElement | null;
      (f?.contentWindow as unknown as { onImport?: (m: string, i?: string) => void } | null)?.onImport?.(msg, id);
    };
  }, []);

  return (
    <div
      style={{
        display: active ? 'block' : 'none',
        position: 'fixed',
        left: 0,
        right: 0,
        top: 0,
        bottom: 'calc(var(--nav-h) + var(--safe-bottom))',
        zIndex: 5,
        background: '#16131d',
      }}
    >
      {inApp ? (
        <iframe
          id="audiobooks-frame"
          title="Audiobooks"
          src={`${import.meta.env.BASE_URL}audiobooks/index.html`}
          style={{ border: 0, width: '100%', height: '100%', display: 'block' }}
        />
      ) : (
        <div style={{ padding: 24, color: '#ece6f5', lineHeight: 1.6 }}>
          <h2 style={{ marginTop: 0 }}>Audiobooks</h2>
          <p>
            Listening to finished audiobooks with the screen off, with read-along highlighting, is part
            of the Narrato Android app.
          </p>
        </div>
      )}
    </div>
  );
}
